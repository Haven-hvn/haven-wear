package haven.mobile.core.cache

import cloud.filecoin.foc.cache.SeekablePiece
import java.io.Closeable
import java.io.IOException

/**
 * Random-access byte source over a piece, however its bytes are arriving.
 * [readAt] blocks until the requested bytes have arrived (or the source is known to be
 * complete, in which case reads clamp to [totalBytes]).
 */
interface PieceByteSource : Closeable {
    /** Total piece size once known; null while the end has not been seen yet. */
    val totalBytes: Long?

    @Throws(IOException::class)
    fun readAt(offset: Long, length: Int): ByteArray

    /** Blocks until the total size is known (the stream completed, or a fetch revealed it). */
    @Throws(IOException::class)
    fun awaitTotalBytes(): Long
}

/** Optional [PieceByteSource] capability: notified once the whole piece verifies and installs. */
interface VerifiedCompletionSource {
    val isComplete: Boolean

    /** Invokes [listener] at most once on verified completion; immediately if already complete. */
    fun onVerifiedComplete(listener: () -> Unit): AutoCloseable
}

/**
 * [PieceByteSource] over foc-cache 0.8.0's seekable piece: every [readAt] demand-prioritizes
 * its blocks in the shared multi-provider transfer, so a media extractor seeking to a
 * trailing container index fetches that range first instead of waiting for the whole piece.
 */
class SeekablePieceSource(
    private val seekable: SeekablePiece,
) : PieceByteSource, VerifiedCompletionSource {

    override val totalBytes: Long? get() = seekable.totalBytes

    override val isComplete: Boolean get() = seekable.isComplete

    /** Bytes committed so far across all blocks (not just the contiguous prefix). */
    val downloadedBytes: Long get() = seekable.downloadedBytes

    @Throws(IOException::class)
    override fun readAt(offset: Long, length: Int): ByteArray = seekable.readAt(offset, length)

    @Throws(IOException::class)
    override fun awaitTotalBytes(): Long = seekable.awaitTotalBytes()

    override fun onVerifiedComplete(listener: () -> Unit): AutoCloseable =
        seekable.onVerifiedComplete(listener)

    override fun close() = seekable.close()
}
