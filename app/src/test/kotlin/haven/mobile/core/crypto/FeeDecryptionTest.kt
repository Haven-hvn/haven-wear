package haven.mobile.core.crypto

import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import dev.ic.kotlin.crypto.fee.Fee
import haven.mobile.core.domain.error.HavenError
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FeeDecryptionTest {

    private val cipher = HavenCipherImpl()

    @Test
    fun `decrypt handles FRC-0120 FEE Scheme 2 COSE_Encrypt blob`() = runBlocking {
        val kek = ByteArray(32) { (it + 1).toByte() }
        val cek = ByteArray(32) { (it + 0x40).toByte() }
        val plaintext = ByteArray(10_000) { (it % 251).toByte() }
        val blob = buildFeeScheme2Blob(kek = kek, cek = cek, plaintext = plaintext, chunkSize = 4096)

        assertTrue("Expected Fee.isFeeBlob to recognize test blob", Fee.isFeeBlob(blob))

        val decrypted = cipher.decrypt(kek, blob, aad = null).getOrThrow()
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `decryptStream handles FRC-0120 FEE Scheme 2 across arbitrary chunk boundaries`() = runBlocking {
        val kek = ByteArray(32) { (it + 7).toByte() }
        val cek = ByteArray(32) { (it + 0x20).toByte() }
        val plaintext = ByteArray(10_000) { ((it * 7) % 251).toByte() }
        val blob = buildFeeScheme2Blob(kek = kek, cek = cek, plaintext = plaintext, chunkSize = 4096)

        // Feed in tiny irregular slices (1, 17, 1337, ...) to exercise envelope + chunk re-assembly.
        val sliceSizes = intArrayOf(1, 1, 17, 50, 1337, 4096, 500)
        val stream = flow {
            var offset = 0
            var idx = 0
            while (offset < blob.size) {
                val len = minOf(sliceSizes[idx % sliceSizes.size], blob.size - offset)
                emit(blob.copyOfRange(offset, offset + len))
                offset += len
                idx++
            }
        }

        val out = ByteArrayOutputStream()
        cipher.decryptStream(kek, stream, aad = null).toList().forEach { out.write(it) }
        assertArrayEquals(plaintext, out.toByteArray())
    }

    @Test
    fun `decryptStream rejects wrong KEK with PlaybackDecryptFailed`() = runBlocking {
        val kek = ByteArray(32) { (it + 1).toByte() }
        val wrongKek = ByteArray(32) { (it + 99).toByte() }
        val cek = ByteArray(32) { (it + 0x40).toByte() }
        val plaintext = ByteArray(5000) { (it % 199).toByte() }
        val blob = buildFeeScheme2Blob(kek = kek, cek = cek, plaintext = plaintext, chunkSize = 4096)

        val result = runCatching {
            cipher.decryptStream(wrongKek, flow { emit(blob) }, aad = null).toList()
        }
        assertTrue(result.exceptionOrNull() is HavenError.PlaybackDecryptFailed)
    }

    @Test
    fun `decryptStream rejects truncated FEE stream`() = runBlocking {
        val kek = ByteArray(32) { (it + 1).toByte() }
        val cek = ByteArray(32) { (it + 0x40).toByte() }
        val plaintext = ByteArray(9000) { (it % 199).toByte() }
        val blob = buildFeeScheme2Blob(kek = kek, cek = cek, plaintext = plaintext, chunkSize = 4096)
        // Drop the final chunk so chunk 1 is treated as last=true with wrong nonce flag.
        val truncated = blob.copyOfRange(0, blob.size - 1000)

        val result = runCatching {
            cipher.decryptStream(kek, flow { emit(truncated) }, aad = null).toList()
        }
        assertTrue(result.exceptionOrNull() is HavenError.PlaybackDecryptFailed)
    }

    // ---- minimal FRC-0120 Scheme 2 encoder for tests ----

    companion object {
        internal fun buildFeeScheme2Blob(
            kek: ByteArray,
            cek: ByteArray,
            plaintext: ByteArray,
            chunkSize: Int = 4096,
        ): ByteArray {
        val baseNonce = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
        val protectedMap = CborValue.CborMap(
            linkedMapOf(
                CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_STREAM),
                CborValue.CborUnsigned(5L) to CborValue.CborByteString(baseNonce),
                CborValue.CborUnsigned(16L) to CborValue.CborTextString(Fee.TYP_FEE),
                CborValue.CborNegative(-1L) to CborValue.CborUnsigned(chunkSize.toLong()),
                CborValue.CborNegative(-65789L) to CborValue.CborUnsigned(plaintext.size.toLong()),
            ),
        )
        val protectedBytes = CborEncoder.encode(protectedMap)
        val wrappedCek = aesKeyWrap(kek, cek)
        val recipient = CborValue.CborArray(
            listOf(
                CborValue.CborByteString(ByteArray(0)),
                CborValue.CborMap(
                    linkedMapOf(
                        CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_A256KW),
                    ),
                ),
                CborValue.CborByteString(wrappedCek),
            ),
        )
        val coseEncrypt = CborValue.CborTag(
            tag = 96L,
            value = CborValue.CborArray(
                listOf(
                    CborValue.CborByteString(protectedBytes),
                    CborValue.CborMap(emptyMap()),
                    CborValue.CborNull,
                    CborValue.CborArray(listOf(recipient)),
                ),
            ),
        )
        val envelopeBytes = CborEncoder.encode(coseEncrypt)
        val aad = CborEncoder.encode(
            CborValue.CborArray(
                listOf(
                    CborValue.CborTextString("Encrypt"),
                    CborValue.CborByteString(protectedBytes),
                    CborValue.CborByteString(ByteArray(0)),
                ),
            ),
        )

        val out = ByteArrayOutputStream()
        out.write(envelopeBytes)
        val chunkCount = maxOf(1, (plaintext.size + chunkSize - 1) / chunkSize)
        for (i in 0 until chunkCount) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, plaintext.size)
            val slice = plaintext.copyOfRange(start, end)
            val isLast = i == chunkCount - 1
            val nonce = ByteArray(12)
            System.arraycopy(baseNonce, 0, nonce, 0, 7)
            nonce[7] = ((i ushr 24) and 0xff).toByte()
            nonce[8] = ((i ushr 16) and 0xff).toByte()
            nonce[9] = ((i ushr 8) and 0xff).toByte()
            nonce[10] = (i and 0xff).toByte()
            nonce[11] = if (isLast) 0x01 else 0x00

            val gcm = Cipher.getInstance("AES/GCM/NoPadding")
            gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            gcm.updateAAD(aad)
            out.write(gcm.doFinal(slice))
        }
        return out.toByteArray()
    }

    private fun aesKeyWrap(kek: ByteArray, plaintext: ByteArray): ByteArray {
        val aiv = byteArrayOf(
            0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(),
            0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(),
        )
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        val n = plaintext.size / 8
        var a = aiv.copyOf()
        val b = Array(n) { i -> plaintext.copyOfRange(i * 8, i * 8 + 8) }
        for (j in 0..5) {
            for (i in 1..n) {
                val block = ByteArray(16)
                System.arraycopy(a, 0, block, 0, 8)
                System.arraycopy(b[i - 1], 0, block, 8, 8)
                val enc = ecb.doFinal(block)
                val msb = enc.copyOfRange(0, 8)
                b[i - 1] = enc.copyOfRange(8, 16)
                val t = (n * j + i).toLong()
                a = ByteArray(8) { k ->
                    (msb[k].toInt() xor ((t ushr (8 * (7 - k))) and 0xff).toInt()).toByte()
                }
            }
        }
        val out = ByteArray(8 + plaintext.size)
        System.arraycopy(a, 0, out, 0, 8)
        for (i in 0 until n) System.arraycopy(b[i], 0, out, 8 + i * 8, 8)
        return out
    }
    }
}
