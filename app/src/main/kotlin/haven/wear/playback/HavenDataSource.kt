package haven.wear.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import haven.mobile.core.domain.error.HavenError
import haven.wear.library.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.InterruptedIOException
import javax.inject.Inject

/**
 * `haven://track/<id>` → playable audio bytes on the watch.
 *
 * Seekable Scheme 2 FEE tracks are served by [FeeDataSource] over a shared [StreamingSession],
 * decrypting only the chunks ExoPlayer reads while foc-cache 0.8.0 streams the piece on demand.
 * Clear tracks stream through [RangeSourceDataSource], and non-seekable fallbacks delegate to
 * [FileDataSource].
 */
@OptIn(UnstableApi::class)
object HavenDataSource {

    const val SCHEME = "haven"

    fun uriFor(id: String): Uri = Uri.Builder().scheme(SCHEME).authority("track").appendPath(id).build()

    fun trackId(uri: Uri): String? =
        uri.takeIf { it.scheme == SCHEME && it.authority == "track" }?.lastPathSegment

    class Factory @Inject constructor(
        private val library: LibraryRepository,
        private val files: TrackFiles,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = FeeAwareDataSource(library, files)
    }
}

@OptIn(UnstableApi::class)
private class FeeAwareDataSource(
    private val library: LibraryRepository,
    private val files: TrackFiles,
) : BaseDataSource(/* isNetwork = */ false) {

    private var inner: DataSource? = null
    private var uri: Uri? = null
    private var session: StreamingSession? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val id = HavenDataSource.trackId(dataSpec.uri)
        val delegate: DataSource
        val delegateSpec: DataSpec
        if (id == null) {
            delegate = FileDataSource()
            delegateSpec = dataSpec
        } else {
            val track = library.track(id)
                ?: throw TrackUnavailableException(HavenError.CacheMiss("This track is no longer in the library."))
            val preparation = try {
                runBlocking { files.prepareStreaming(track.item) }
            } catch (e: HavenError) {
                throw TrackUnavailableException(e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("cancelled")
            } catch (e: CancellationException) {
                throw InterruptedIOException("cancelled")
            }
            when (preparation) {
                is TrackFiles.StreamingPreparation.PlayFile -> {
                    delegate = FileDataSource()
                    delegateSpec = dataSpec.withUri(Uri.fromFile(preparation.file))
                }
                is TrackFiles.StreamingPreparation.FeeStream -> {
                    val borrowed = preparation.session.also { it.acquire() }
                    session = borrowed
                    delegate = FeeDataSource(
                        source = borrowed.source,
                        key = ByteArray(0),
                        keyIsKek = false,
                        plaintextLength = borrowed.lengthBytes,
                        preloadedEnvelope = borrowed.envelope,
                        preloadedCek = borrowed.cek,
                        ownsSource = false,
                    )
                    delegateSpec = dataSpec
                }
                is TrackFiles.StreamingPreparation.PlainStream -> {
                    val borrowed = preparation.session.also { it.acquire() }
                    session = borrowed
                    delegate = RangeSourceDataSource(
                        source = borrowed.source,
                        lengthBytes = borrowed.lengthBytes,
                        ownsSource = false,
                    )
                    delegateSpec = dataSpec
                }
            }
        }
        inner = delegate
        val length = delegate.open(delegateSpec)
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val result = checkNotNull(inner) { "read before open" }.read(buffer, offset, length)
        if (result > 0) bytesTransferred(result)
        return result
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            inner?.close()
        } finally {
            inner = null
            session?.release()
            session = null
            transferEnded()
        }
    }
}

/** Carries the unlock failure through ExoPlayer so the service can explain it. */
class TrackUnavailableException(val reason: HavenError) : IOException(reason.message, reason)
