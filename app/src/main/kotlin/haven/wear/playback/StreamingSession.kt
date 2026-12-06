package haven.wear.playback

import dev.ic.kotlin.crypto.fee.FeeEnvelope
import dev.ic.kotlin.crypto.fee.FeeRangeSource
import haven.mobile.core.cache.PieceByteSource
import haven.mobile.core.cache.VerifiedCompletionSource
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared per-piece playback state kept alive across ExoPlayer's seek-driven
 * `DataSource.close()`/`open()` cycles (`open(0) -> close() -> open(end) -> close() ->
 * open(start)` for a trailing container index).
 *
 * One session owns the seekable piece lease, its CAR-indexed [FeeRangeSource], the parsed
 * FEE [envelope] and the once-unwrapped CEK, so a seek re-open re-reads zero head bytes,
 * re-parses no CBOR, re-runs no A256KW unwrap, and — critically — never closes the foc
 * transfer that a plain `DataSource.close()` used to abort. Individual DataSources borrow
 * the session via [acquire]/[release]; the owner (MediaStager) [close]s it when the piece
 * is forgotten or the identity leaves.
 */
class StreamingSession(
    val recordKey: String,
    val pieceCid: String,
    val source: FeeRangeSource,
    /** Parsed once at session creation; null for clear (unencrypted) media. */
    val envelope: FeeEnvelope?,
    /** CEK unwrapped once at session creation; null for clear media. */
    val cek: ByteArray?,
    /** Declared plaintext length for gated media; total blob length for clear media. */
    val lengthBytes: Long,
    pieceSource: PieceByteSource? = null,
    onVerifiedComplete: (() -> Unit)? = null,
) : Closeable {

    private val borrowers = AtomicInteger(0)
    private val completionSubscription: AutoCloseable? =
        if (pieceSource is VerifiedCompletionSource && onVerifiedComplete != null) {
            pieceSource.onVerifiedComplete(onVerifiedComplete)
        } else {
            null
        }

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    /** Number of DataSources currently borrowing this session (diagnostics/tests). */
    val borrowerCount: Int get() = borrowers.get()

    fun acquire() {
        check(!closed) { "StreamingSession for $pieceCid is closed" }
        borrowers.incrementAndGet()
    }

    fun release() {
        borrowers.decrementAndGet()
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        runCatching { completionSubscription?.close() }
        (source as? Closeable)?.close()
        cek?.fill(0)
    }
}
