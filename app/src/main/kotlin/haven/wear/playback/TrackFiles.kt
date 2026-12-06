package haven.wear.playback

import android.content.Context
import android.media.MediaMetadataRetriever
import cloud.filecoin.foc.cache.PieceTransform
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.ic.kotlin.crypto.fee.Fee
import dev.ic.kotlin.crypto.fee.FeeRangeSource
import haven.mobile.core.cache.HavenCache
import haven.mobile.core.cache.PieceByteSource
import haven.mobile.core.crypto.HavenCipher
import haven.mobile.core.crypto.stripCarContainer
import haven.mobile.core.domain.MediaItem
import haven.mobile.core.domain.error.HavenError
import haven.mobile.core.haven.aol.HavenAol
import haven.mobile.core.wallet.WalletSession
import haven.wear.di.AppScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Playable media access on the watch.
 *
 * Uses foc-cache 0.8.0's demand-prioritized seekable streaming (`openSeekablePiece`) and
 * chunk-by-chunk FRC-0120 FEE (Scheme 2) decryption (`FeeDataSource` + `StreamingSession`),
 * so playback starts immediately while the piece downloads in the background and seeking
 * only fetches/decrypts the needed chunks.
 *
 * Once a piece is cached whole in foc, `CarFeeRangeSource` + `FeeDataSource` plays it directly
 * from disk with O(1) seeking and no second plaintext copy. Scheme 1 (single-shot) blobs or
 * envelopes without a declared plaintext length fall back to decrypting to a staged file.
 */
@Singleton
class TrackFiles @Inject constructor(
    @ApplicationContext context: Context,
    private val havenAol: HavenAol,
    private val wallet: WalletSession,
    private val cache: HavenCache,
    private val cipher: HavenCipher,
    private val artwork: ArtworkStore,
    @AppScope private val scope: CoroutineScope,
) {
    /** How one track should be opened by ExoPlayer: a local file or a seekable stream. */
    sealed interface StreamingPreparation {
        data class PlayFile(val file: File) : StreamingPreparation

        /** Gated audio decrypted chunk-by-chunk from a shared [StreamingSession]. */
        class FeeStream(val session: StreamingSession) : StreamingPreparation

        /** Clear (unencrypted) audio served straight from a shared [StreamingSession]. */
        class PlainStream(val session: StreamingSession) : StreamingPreparation
    }

    /** Small covers pulled from each track's embedded picture. Pruned along with evicted tracks. */
    private val artDir = File(context.filesDir, "art").apply { mkdirs() }

    /** Fallback directory for non-seekable (Scheme 1) decrypted tracks. */
    private val stagedDir = File(context.cacheDir, "staged").apply { mkdirs() }

    /** Live streaming sessions by track id; reused across ExoPlayer seek open/close cycles. */
    private val streamingSessions = ConcurrentHashMap<String, StreamingSession>()

    /** One background fetch at a time: prefetch must never compete with the track that's playing. */
    private val prefetchPermit = Semaphore(1)

    fun artFile(pieceCid: String): File = File(artDir, "$pieceCid.jpg")

    /**
     * Prepares [item] for progressive seekable playback when possible, falling back to a
     * local file otherwise. Repeat opens for one track reuse its [StreamingSession], so
     * ExoPlayer's seek `close()`/`open()` cycles cost no re-fetch, re-parse, or re-unwrap.
     */
    suspend fun prepareStreaming(item: MediaItem): StreamingPreparation = withContext(Dispatchers.IO) {
        val piece = item.pieceRef ?: throw HavenError.CacheMiss("This track has no stored content.")
        streamingSessions[item.id]
            ?.takeIf { it.pieceCid == piece.pieceCid && !it.isClosed }
            ?.let { return@withContext preparationFor(it, item.isEncrypted) }

        // Acquire and verify the decryption key BEFORE downloading the piece so an
        // unauthorized or unavailable gate fails fast without wasting watch bandwidth.
        val contentKey = if (item.isEncrypted) {
            havenAol.decrypt(item, wallet).getOrThrow()
        } else {
            null
        }

        // Seekable streaming first for not-yet-cached pieces: foc's demand-prioritized
        // transfer serves the head, trailing index, and playhead on demand while the rest
        // downloads and verifies in the background.
        if (!cache.exists(piece.pieceCid)) {
            trySeekableStreaming(item, piece.pieceCid, contentKey)?.let { return@withContext it }
        }

        // Already cached whole (or seekable streaming unavailable): open the raw cached piece
        // with CarFeeRangeSource so Scheme 2 tracks still play directly with O(1) seeking.
        val rawFile = cache.file(piece).getOrThrow()
        runCatching {
            sessionPreparation(item, piece.pieceCid, contentKey, CarFeeRangeSource(rawFile), pieceSource = null)
        }.getOrElse { err ->
            Timber.i("Progressive FEE playback unavailable for %s, falling back to file: %s", item.id, err.message)
            if (!item.isEncrypted) {
                if (!artFile(piece.pieceCid).isFile) saveCover(item, rawFile)
                StreamingPreparation.PlayFile(rawFile)
            } else {
                val staged = decryptToStagedFile(item, piece.pieceCid, rawFile, requireNotNull(contentKey))
                if (!artFile(piece.pieceCid).isFile) saveCover(item, staged)
                StreamingPreparation.PlayFile(staged)
            }
        }
    }

    /** The playable file for [item], fetching and (for gated tracks) decrypting it first if needed. */
    suspend fun file(item: MediaItem): File = withContext(Dispatchers.IO) {
        val piece = item.pieceRef ?: throw HavenError.CacheMiss("This track has no stored content.")
        val transform = if (item.isEncrypted && !cache.exists(piece.pieceCid)) {
            val key = havenAol.decrypt(item, wallet).getOrThrow()
            decryptOnce(key)
        } else {
            null
        }
        val file = cache.file(piece, transform).getOrThrow()
        if (!artFile(piece.pieceCid).isFile) saveCover(item, file)
        file
    }

    /** Gets the next few queued tracks onto the watch before they're needed. */
    fun prefetch(items: List<MediaItem>) {
        items.forEach { item ->
            scope.launch {
                val piece = item.pieceRef ?: return@launch
                if (cache.exists(piece.pieceCid)) return@launch
                prefetchPermit.withPermit {
                    runCatching {
                        // Verify gate access before prefetching gated tracks.
                        if (item.isEncrypted) havenAol.decrypt(item, wallet).getOrThrow()
                        cache.fetch(piece).getOrThrow()
                    }
                }
            }
        }
    }

    /** Closes and forgets the active streaming session for [trackId], if any. */
    fun forget(trackId: String) {
        streamingSessions.remove(trackId)?.let { runCatching { it.close() } }
    }

    /** Closes all active streaming sessions (e.g. when PlaybackService is destroyed). */
    fun closeSessions() {
        val sessions = streamingSessions.values.toList()
        streamingSessions.clear()
        sessions.forEach { runCatching { it.close() } }
    }

    /** Drops covers whose track foc has evicted. */
    suspend fun pruneArt() = withContext(Dispatchers.IO) {
        artDir.listFiles()?.forEach { f ->
            if (!cache.exists(f.nameWithoutExtension)) f.delete()
        }
    }

    private fun preparationFor(session: StreamingSession, encrypted: Boolean): StreamingPreparation =
        if (encrypted) StreamingPreparation.FeeStream(session) else StreamingPreparation.PlainStream(session)

    private suspend fun trySeekableStreaming(
        item: MediaItem,
        pieceCid: String,
        contentKey: ByteArray?,
    ): StreamingPreparation? {
        val piece = item.pieceRef ?: return null
        val pieceSource = runCatching { cache.openSeekablePiece(piece) }.getOrNull() ?: return null
        val source = ProgressiveCarFeeRangeSource(pieceSource)
        return try {
            sessionPreparation(item, pieceCid, contentKey, source, pieceSource = pieceSource)
        } catch (e: CancellationException) {
            runCatching { source.close() }
            throw e
        } catch (e: Exception) {
            Timber.i("Seekable streaming unavailable for %s, fetching whole piece: %s", item.id, e.message)
            runCatching { source.close() }
            null
        }
    }

    private fun sessionPreparation(
        item: MediaItem,
        pieceCid: String,
        contentKey: ByteArray?,
        source: FeeRangeSource,
        pieceSource: PieceByteSource?,
    ): StreamingPreparation {
        try {
            val session = if (item.isEncrypted) {
                val key = contentKey ?: throw IllegalStateException("encrypted piece without a key")
                val env = Fee.readEnvelope(source)
                val plaintextLength = env.plaintextLengthLong
                require(env.alg == Fee.ALG_STREAM && plaintextLength != null) {
                    "not a seekable Scheme 2 blob"
                }
                val cek = if (env.tag == FEE_TAG_ENCRYPT) env.unwrapCek(key) else key.copyOf()
                StreamingSession(
                    recordKey = item.id,
                    pieceCid = pieceCid,
                    source = source,
                    envelope = env,
                    cek = cek,
                    lengthBytes = plaintextLength,
                    pieceSource = pieceSource,
                )
            } else {
                StreamingSession(
                    recordKey = item.id,
                    pieceCid = pieceCid,
                    source = source,
                    envelope = null,
                    cek = null,
                    lengthBytes = source.sizeLong(),
                    pieceSource = pieceSource,
                )
            }
            val existing = streamingSessions.putIfAbsent(item.id, session)
            if (existing != null) {
                session.close()
                return preparationFor(existing, item.isEncrypted)
            }
            return preparationFor(session, item.isEncrypted)
        } catch (e: Exception) {
            runCatching { (source as? Closeable)?.close() }
            throw e
        }
    }

    /**
     * Fallback for non-seekable (Scheme 1) FEE blobs or legacy already-decrypted files
     * left in foc by older builds.
     */
    private suspend fun decryptToStagedFile(
        item: MediaItem,
        pieceCid: String,
        rawFile: File,
        key: ByteArray,
    ): File {
        val out = File(stagedDir, "$pieceCid.bin")
        if (out.isFile && out.length() > 0) return out
        val tmp = File(stagedDir, "$pieceCid.bin.tmp")
        return try {
            val ciphertext = flow {
                rawFile.inputStream().use { input ->
                    val buf = ByteArray(CHUNK)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        emit(buf.copyOf(n))
                    }
                }
            }
            var written = 0L
            tmp.outputStream().use { output ->
                cipher.decryptStream(key, ciphertext.stripCarContainer(), null).collect { chunk ->
                    written += chunk.size
                    if (written > MAX_TRACK_BYTES) {
                        throw HavenError.PlaybackStreamError("This track is too large for a watch.")
                    }
                    output.write(chunk)
                }
            }
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            out
        } catch (e: HavenError.PlaybackDecryptFailed) {
            tmp.delete()
            // Legacy builds stored decrypted audio directly in foc; if rawFile is not a valid
            // FEE envelope, let ExoPlayer try playing it directly.
            Timber.w(e, "Staged FEE decrypt failed for %s; falling back to cached file", item.id)
            rawFile
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun decryptOnce(key: ByteArray) = PieceTransform { _, input, output ->
        val ciphertext = flow {
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                emit(buf.copyOf(n))
            }
        }
        var written = 0L
        cipher.decryptStream(key, ciphertext.stripCarContainer(), null).collect { chunk ->
            written += chunk.size
            if (written > MAX_TRACK_BYTES) throw HavenError.PlaybackStreamError("This track is too large for a watch.")
            output.write(chunk)
        }
    }

    /** Embedded cover → a small image, so the library shows it before playback. */
    private fun saveCover(item: MediaItem, audio: File) {
        val cid = item.pieceRef?.pieceCid ?: return
        val picture = runCatching {
            MediaMetadataRetriever().run {
                try {
                    setDataSource(audio.path)
                    embeddedPicture
                } finally {
                    release()
                }
            }
        }.getOrNull() ?: return
        artwork.save(item.id, picture, artFile(cid))
    }

    private companion object {
        const val CHUNK = 256 * 1024
        const val MAX_TRACK_BYTES = 512L * 1024 * 1024
        const val FEE_TAG_ENCRYPT = 96L
    }
}
