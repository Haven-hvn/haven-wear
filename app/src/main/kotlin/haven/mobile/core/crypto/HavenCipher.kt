package haven.mobile.core.crypto

import dev.ic.kotlin.crypto.fee.Fee
import dev.ic.kotlin.crypto.fee.FeeEnvelope
import haven.mobile.core.domain.error.HavenError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import timber.log.Timber
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Filecoin Encryption Envelope (FEE / FRC-0120) decryption for Haven content.
 *
 * Two entry points:
 *
 *  - [decrypt] takes a whole buffer. Fine for small payloads.
 *  - [decryptStream] is a constant-memory pipeline: it parses the CBOR COSE envelope, unwraps the
 *    per-file CEK via A256KW (or uses the key directly for COSE_Encrypt0), and decrypts each
 *    STREAM chunk (`-65793`) as it arrives in `O(chunk_size)` RAM.
 */
interface HavenCipher {
    suspend fun decrypt(key: ByteArray, ciphertext: ByteArray, aad: ByteArray?): Result<ByteArray>

    /**
     * Incremental FEE decrypt. Emissions are plaintext runs in order; a consumer can write each
     * one straight to a sink and never hold the whole payload.
     */
    fun decryptStream(
        key: ByteArray,
        ciphertext: Flow<ByteArray>,
        aad: ByteArray?,
    ): Flow<ByteArray>
}

/**
 * FRC-0120 FEE-only implementation backed by `io.github.haven-hvn:ic-crypto-fee`.
 *
 * Supports:
 * - `COSE_Encrypt` (CBOR tag 96) with A256KW wrapped per-file CEK (`key` is the 32-byte VetKD KEK).
 * - `COSE_Encrypt0` (CBOR tag 16) with direct CEK (`key` is the 32-byte CEK).
 * - Scheme 2 (`-65793`, AES-256-GCM STREAM) in constant memory.
 * - Scheme 1 (`3`, single-shot AES-256-GCM) bounded by [MAX_SINGLE_SHOT_BYTES].
 */
class HavenCipherImpl @javax.inject.Inject constructor() : HavenCipher {

    companion object {
        private const val GCM_TAG_SIZE = 16
        private const val GCM_TAG_BITS = 128

        /** Maximum size of a CBOR FEE (FRC-0120) envelope prefix. */
        private const val MAX_FEE_ENVELOPE_BYTES = 1024 * 1024

        /** Ceiling for Scheme 1 single-shot payloads (non-streaming). */
        private const val MAX_SINGLE_SHOT_BYTES = 32 * 1024 * 1024

        /** CBOR tag for COSE_Encrypt (wrapped CEK). */
        private const val FEE_TAG_ENCRYPT = 96L
    }

    override suspend fun decrypt(key: ByteArray, ciphertext: ByteArray, aad: ByteArray?): Result<ByteArray> {
        return try {
            val env = Fee.parseEnvelope(ciphertext)
            val plain = if (env.tag == FEE_TAG_ENCRYPT) {
                Fee.decryptBytesWithKek(ciphertext, key)
            } else {
                Fee.decryptBlobWithCek(ciphertext, key)
            }
            Result.success(plain)
        } catch (e: HavenError) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(HavenError.PlaybackDecryptFailed(e.message ?: "FEE decrypt failed", e))
        }
    }

    override fun decryptStream(
        key: ByteArray,
        ciphertext: Flow<ByteArray>,
        aad: ByteArray?,
    ): Flow<ByteArray> = flow {
        val buffer = FrameBuffer()
        var state = State.HEADER
        var feeEnvelope: FeeEnvelope? = null
        var feeCek: ByteArray? = null
        var feeChunkIndex = 0
        var feePlaintextBytes = 0L

        try {
            ciphertext.collect { incoming ->
                if (incoming.isEmpty()) return@collect
                buffer.append(incoming)

                if (state == State.HEADER) {
                    val prefix = buffer.peekBytes(buffer.available)
                    val parsed = try {
                        Fee.parseEnvelope(prefix)
                    } catch (e: IllegalArgumentException) {
                        if (isFeeTruncationError(e) && buffer.available < MAX_FEE_ENVELOPE_BYTES) {
                            return@collect
                        }
                        throw HavenError.PlaybackDecryptFailed(
                            "Invalid FEE envelope: ${e.message ?: e::class.java.simpleName}",
                            e,
                        )
                    }
                    feeEnvelope = parsed
                    buffer.skip(parsed.envelopeLength)
                    feeCek = try {
                        if (parsed.tag == FEE_TAG_ENCRYPT) {
                            parsed.unwrapCek(key)
                        } else {
                            key.copyOf()
                        }
                    } catch (e: Exception) {
                        throw HavenError.PlaybackDecryptFailed(
                            "FEE CEK unwrap failed: ${e.message ?: e::class.java.simpleName}",
                            e,
                        )
                    }
                    state = if (parsed.alg == Fee.ALG_STREAM) {
                        State.STREAM
                    } else {
                        State.SINGLE_SHOT
                    }
                }

                if (state == State.STREAM) {
                    val env = requireNotNull(feeEnvelope)
                    val cek = requireNotNull(feeCek)
                    val stride = env.chunkSize + GCM_TAG_SIZE
                    // Keep at least 1 byte buffered so we never decrypt the final chunk with last=false.
                    while (buffer.available > stride) {
                        val chunkCt = buffer.consume(stride)
                        val nonce = feeChunkNonce(env.baseNonce, feeChunkIndex, last = false)
                        val plain = aesGcmDecrypt(
                            cek,
                            nonce,
                            chunkCt,
                            env.aad,
                            chunkIndex = feeChunkIndex,
                            framing = "fee-stream",
                        )
                        feePlaintextBytes += plain.size
                        feeChunkIndex++
                        emit(plain)
                    }
                    return@collect
                }

                if (state == State.SINGLE_SHOT) {
                    if (buffer.available > MAX_SINGLE_SHOT_BYTES) {
                        throw HavenError.PlaybackDecryptFailed(
                            "FEE Scheme 1 payload exceeded ${MAX_SINGLE_SHOT_BYTES / (1024 * 1024)}MB — refusing to buffer",
                        )
                    }
                }
            }

            when (state) {
                State.STREAM -> {
                    val env = requireNotNull(feeEnvelope)
                    val cek = requireNotNull(feeCek)
                    val stride = env.chunkSize + GCM_TAG_SIZE
                    val remaining = buffer.available
                    if (remaining < GCM_TAG_SIZE || remaining > stride) {
                        throw HavenError.PlaybackDecryptFailed(
                            "FEE stream ended with invalid final chunk size ($remaining)",
                        )
                    }
                    if (remaining == GCM_TAG_SIZE && feeChunkIndex > 0) {
                        throw HavenError.PlaybackDecryptFailed(
                            "FEE stream ended with a trailing empty chunk",
                        )
                    }
                    val finalCt = buffer.consume(remaining)
                    val nonce = feeChunkNonce(env.baseNonce, feeChunkIndex, last = true)
                    val plain = aesGcmDecrypt(
                        cek,
                        nonce,
                        finalCt,
                        env.aad,
                        chunkIndex = feeChunkIndex,
                        framing = "fee-stream-final",
                    )
                    feePlaintextBytes += plain.size
                    val declared = env.plaintextLength
                    if (declared != null && feePlaintextBytes != declared.toLong()) {
                        throw HavenError.PlaybackDecryptFailed(
                            "FEE plaintext length mismatch: expected $declared, got $feePlaintextBytes",
                        )
                    }
                    if (plain.isNotEmpty()) {
                        emit(plain)
                    }
                }

                State.SINGLE_SHOT -> {
                    val env = requireNotNull(feeEnvelope)
                    val cek = requireNotNull(feeCek)
                    val body = buffer.consume(buffer.available)
                    if (body.size < GCM_TAG_SIZE) {
                        throw HavenError.PlaybackDecryptFailed("FEE Scheme 1 ciphertext too short")
                    }
                    emit(
                        aesGcmDecrypt(
                            cek,
                            env.baseNonce,
                            body,
                            env.aad,
                            chunkIndex = null,
                            framing = "fee-scheme1",
                        ),
                    )
                }

                State.HEADER -> throw HavenError.PlaybackDecryptFailed(
                    "Stream ended before a complete FEE envelope",
                )
            }
        } finally {
            feeCek?.fill(0)
        }
    }.flowOn(Dispatchers.Default)

    private enum class State { HEADER, STREAM, SINGLE_SHOT }

    private fun isFeeTruncationError(e: IllegalArgumentException): Boolean {
        val msg = (e.message ?: "").lowercase()
        return msg.contains("premature") || msg.contains("truncat") ||
            msg.contains("unexpected end") || msg.contains("unexpected eof") ||
            msg.contains("not enough") || msg.contains("short")
    }

    private fun feeChunkNonce(baseNonce7: ByteArray, index: Int, last: Boolean): ByteArray {
        require(baseNonce7.size == 7) { "FEE Scheme 2 base nonce must be 7 bytes" }
        val out = ByteArray(12)
        System.arraycopy(baseNonce7, 0, out, 0, 7)
        out[7] = ((index ushr 24) and 0xff).toByte()
        out[8] = ((index ushr 16) and 0xff).toByte()
        out[9] = ((index ushr 8) and 0xff).toByte()
        out[10] = (index and 0xff).toByte()
        out[11] = if (last) 0x01 else 0x00
        return out
    }

    private fun aesGcmDecrypt(
        key: ByteArray,
        iv: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray?,
        chunkIndex: Int?,
        framing: String,
    ): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            if (aad != null) cipher.updateAAD(aad)
            cipher.doFinal(ciphertextAndTag)
        } catch (e: GeneralSecurityException) {
            val keySha = MessageDigest.getInstance("SHA-256").digest(key).toHex()
            val chunkLabel = chunkIndex?.toString() ?: "single"
            val ivHex = iv.toHex()
            Timber.w(
                e,
                "aesGcmDecrypt failed framing=%s chunk=%s iv=%s ctLen=%d keySha=%s",
                framing,
                chunkLabel,
                ivHex,
                ciphertextAndTag.size,
                keySha,
            )
            throw HavenError.PlaybackDecryptFailed(
                "${e::class.java.simpleName}: ${e.message ?: "AES-GCM decryption failed"} " +
                    "[$framing chunk=$chunkLabel iv=$ivHex ctLen=${ciphertextAndTag.size} keySha=${keySha.take(16)}]",
                e,
            )
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/**
 * Re-framing buffer for [HavenCipherImpl.decryptStream].
 *
 * Holds only the bytes that have arrived but not yet been decrypted — one partial chunk in the
 * steady state. Compacts in place instead of reallocating per read.
 */
private class FrameBuffer(initialCapacity: Int = 64 * 1024) {
    private var data = ByteArray(initialCapacity)
    private var readPosition = 0
    private var writePosition = 0

    val available: Int get() = writePosition - readPosition

    fun append(bytes: ByteArray) {
        ensureCapacity(bytes.size)
        System.arraycopy(bytes, 0, data, writePosition, bytes.size)
        writePosition += bytes.size
    }

    fun peekBytes(count: Int): ByteArray = data.copyOfRange(readPosition, readPosition + count)

    fun consume(count: Int): ByteArray {
        val out = data.copyOfRange(readPosition, readPosition + count)
        readPosition += count
        return out
    }

    fun skip(count: Int) {
        readPosition += count
    }

    private fun ensureCapacity(incoming: Int) {
        if (writePosition + incoming <= data.size) return

        if (readPosition > 0) {
            System.arraycopy(data, readPosition, data, 0, available)
            writePosition = available
            readPosition = 0
        }
        if (writePosition + incoming <= data.size) return

        var capacity = data.size
        while (capacity < writePosition + incoming) capacity *= 2
        data = data.copyOf(capacity)
    }
}
