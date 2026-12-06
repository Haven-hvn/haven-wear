package haven.mobile.core.cache

import cloud.filecoin.foc.cache.FocChain
import cloud.filecoin.foc.cache.PieceRef
import cloud.filecoin.foc.cache.PieceTransform
import kotlinx.coroutines.flow.Flow
import java.io.File

interface HavenCache {
    /**
     * Best-effort pre-fill of the on-chain SP registry for [chains], at session start, so the
     * first piece miss is not the call that pays for the registry read. Default no-op for fakes.
     */
    suspend fun warmupProviders(chains: List<FocChain>) {}

    suspend fun get(ref: PieceRef): Result<ByteArray>
    fun stream(ref: PieceRef): Flow<ByteArray>

    /**
     * Live variant of [stream]: emits the piece's contiguous prefix while foc's fanout
     * transfer is still running (foc-cache 0.7.0+).
     */
    fun streamLive(ref: PieceRef): Flow<ByteArray> = stream(ref)

    /**
     * The piece as a local file; on a miss it's fetched and [transform]ed once, and the output is
     * what's kept. Use one transform per piece consistently (see foc's `PieceTransform`).
     */
    suspend fun file(ref: PieceRef, transform: PieceTransform? = null): Result<File>

    /**
     * Opens [ref] as a demand-prioritized random-access [PieceByteSource] (foc-cache 0.8.0
     * `openSeekable`): reads at any offset fetch their blocks first while background
     * prefetch continues, and the transfer still verifies the whole piece before install.
     * Returns null when the piece is already cached whole — callers then use the [file] path.
     */
    suspend fun openSeekablePiece(ref: PieceRef): PieceByteSource? = null

    suspend fun isAvailable(ref: PieceRef): Boolean = true
    suspend fun exists(pieceCid: String): Boolean
    suspend fun fetch(ref: PieceRef): Result<Unit>
    suspend fun remove(pieceCid: String)
    suspend fun space(): CacheSpace
    suspend fun clearFor(walletAddress: String)
    suspend fun clearExpiredFor(walletAddress: String)
}