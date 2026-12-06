package haven.wear.playback

import androidx.media3.common.C
import dev.ic.kotlin.cbor.CborEncoder
import dev.ic.kotlin.cbor.CborValue
import dev.ic.kotlin.crypto.fee.Fee
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FeeDataSourceTest {

    @TempDir
    lateinit var tempDir: File

    private val kek = ByteArray(32) { (it + 1).toByte() }
    private val cek = ByteArray(32) { (it + 0x40).toByte() }
    private val plaintext = ByteArray(10_000) { ((it * 7) % 251).toByte() }

    @Test
    fun `car source exposes blob bytes across raw blocks and skips dag-pb`() {
        val blob = buildBlob()
        val file = writeCar(blob, splitAt = 1_234, withDagPb = true)
        CarFeeRangeSource(file).use { source ->
            assertEquals(blob.size, source.size())
            assertArrayEquals(blob.copyOfRange(0, 100), source.readAt(0, 100))
            assertArrayEquals(blob.copyOfRange(1_200, 2_000), source.readAt(1_200, 800))
            assertArrayEquals(
                blob.copyOfRange(blob.size - 50, blob.size),
                source.readAt(blob.size - 50, 50),
            )
        }
    }

    @Test
    fun `car source treats a non-CAR file as the blob itself`() {
        val blob = buildBlob()
        val file = File(tempDir, "raw.fee").apply { writeBytes(blob) }
        CarFeeRangeSource(file).use { source ->
            assertArrayEquals(blob.copyOfRange(500, 900), source.readAt(500, 400))
        }
    }

    @Test
    fun `reads whole plaintext sequentially in small reads`() {
        val ds = dataSourceFor(writeCar(buildBlob(), splitAt = 777, withDagPb = false))
        assertEquals(plaintext.size.toLong(), ds.begin(0, C.LENGTH_UNSET.toLong()))
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(137)
        while (true) {
            val read = ds.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            out.write(buffer, 0, read)
        }
        assertArrayEquals(plaintext, out.toByteArray())
        ds.close()
    }

    @Test
    fun `seek reads only the requested range across a chunk boundary`() {
        val ds = dataSourceFor(writeCar(buildBlob(), splitAt = 777, withDagPb = false))
        // Chunk size is 4096 in the test blob; this range straddles chunks 1 and 2.
        assertEquals(2_000L, ds.begin(3_500, 2_000))
        val buffer = ByteArray(2_000)
        var done = 0
        while (done < buffer.size) {
            val read = ds.read(buffer, done, buffer.size - done)
            if (read == C.RESULT_END_OF_INPUT) break
            done += read
        }
        assertEquals(2_000, done)
        assertArrayEquals(plaintext.copyOfRange(3_500, 5_500), buffer)
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(buffer, 0, 1))
        ds.close()
    }

    @Test
    fun `open at end returns zero and reads end of input`() {
        val ds = dataSourceFor(writeCar(buildBlob(), splitAt = 777, withDagPb = false))
        assertEquals(0L, ds.begin(plaintext.size.toLong(), C.LENGTH_UNSET.toLong()))
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(8), 0, 8))
        ds.close()
    }

    @Test
    fun `wrong kek fails the read as IOException`() {
        val wrong = FeeDataSource(
            source = CarFeeRangeSource(writeCar(buildBlob(), splitAt = 777, withDagPb = false)),
            key = ByteArray(32) { (it + 99).toByte() },
            keyIsKek = true,
            plaintextLength = plaintext.size.toLong(),
        )
        wrong.begin(0, C.LENGTH_UNSET.toLong())
        assertThrows(IOException::class.java) { wrong.read(ByteArray(64), 0, 64) }
        wrong.close()
    }

    private fun dataSourceFor(file: File) = FeeDataSource(
        source = CarFeeRangeSource(file),
        key = kek.copyOf(),
        keyIsKek = true,
        plaintextLength = plaintext.size.toLong(),
    )

    private fun <T> CarFeeRangeSource.use(block: (CarFeeRangeSource) -> T): T =
        try {
            block(this)
        } finally {
            close()
        }

    // ---- CAR wrapper ----

    private fun writeCar(blob: ByteArray, splitAt: Int, withDagPb: Boolean): File {
        val out = ByteArrayOutputStream()
        val header = CborEncoder.encode(
            CborValue.CborMap(
                linkedMapOf(
                    CborValue.CborTextString("roots") to CborValue.CborArray(emptyList()),
                    CborValue.CborTextString("version") to CborValue.CborUnsigned(1L),
                ),
            ),
        )
        out.write(varint(header.size.toLong()))
        out.write(header)
        fun frame(codec: Long, payload: ByteArray) {
            val cid = cid(codec, payload)
            out.write(varint((cid.size + payload.size).toLong()))
            out.write(cid)
            out.write(payload)
        }
        frame(RAW_CODEC, blob.copyOfRange(0, splitAt))
        if (withDagPb) frame(DAG_PB_CODEC, byteArrayOf(0x0A, 0x02, 0x08, 0x01))
        frame(RAW_CODEC, blob.copyOfRange(splitAt, blob.size))
        return File(tempDir, "piece-${System.nanoTime()}.car").apply { writeBytes(out.toByteArray()) }
    }

    private fun cid(codec: Long, payload: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        val out = ByteArrayOutputStream()
        out.write(varint(1))
        out.write(varint(codec))
        out.write(varint(0x12))
        out.write(varint(digest.size.toLong()))
        out.write(digest)
        return out.toByteArray()
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        do {
            var b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) b = b or 0x80
            out.write(b)
        } while (v != 0L)
        return out.toByteArray()
    }

    // ---- FEE Scheme 2 blob (mirrors core-crypto FeeDecryptionTest's encoder) ----

    private fun buildBlob(chunkSize: Int = 4096): ByteArray {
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
        val recipient = CborValue.CborArray(
            listOf(
                CborValue.CborByteString(ByteArray(0)),
                CborValue.CborMap(
                    linkedMapOf(CborValue.CborUnsigned(1L) to CborValue.CborNegative(Fee.ALG_A256KW)),
                ),
                CborValue.CborByteString(aesKeyWrap(kek, cek)),
            ),
        )
        val envelopeBytes = CborEncoder.encode(
            CborValue.CborTag(
                tag = 96L,
                value = CborValue.CborArray(
                    listOf(
                        CborValue.CborByteString(protectedBytes),
                        CborValue.CborMap(emptyMap()),
                        CborValue.CborNull,
                        CborValue.CborArray(listOf(recipient)),
                    ),
                ),
            ),
        )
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
            val slice = plaintext.copyOfRange(i * chunkSize, minOf((i + 1) * chunkSize, plaintext.size))
            val nonce = ByteArray(12)
            System.arraycopy(baseNonce, 0, nonce, 0, 7)
            nonce[7] = ((i ushr 24) and 0xff).toByte()
            nonce[8] = ((i ushr 16) and 0xff).toByte()
            nonce[9] = ((i ushr 8) and 0xff).toByte()
            nonce[10] = (i and 0xff).toByte()
            nonce[11] = if (i == chunkCount - 1) 0x01 else 0x00
            val gcm = Cipher.getInstance("AES/GCM/NoPadding")
            gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            gcm.updateAAD(aad)
            out.write(gcm.doFinal(slice))
        }
        return out.toByteArray()
    }

    private fun aesKeyWrap(kek: ByteArray, plain: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        val n = plain.size / 8
        var a = ByteArray(8) { 0xA6.toByte() }
        val b = Array(n) { plain.copyOfRange(it * 8, it * 8 + 8) }
        for (j in 0..5) {
            for (i in 1..n) {
                val block = ByteArray(16)
                System.arraycopy(a, 0, block, 0, 8)
                System.arraycopy(b[i - 1], 0, block, 8, 8)
                val enc = ecb.doFinal(block)
                val msb = enc.copyOfRange(0, 8)
                b[i - 1] = enc.copyOfRange(8, 16)
                val t = (n * j + i).toLong()
                a = ByteArray(8) { k -> (msb[k].toInt() xor ((t ushr (8 * (7 - k))) and 0xff).toInt()).toByte() }
            }
        }
        val out = ByteArray(8 + plain.size)
        System.arraycopy(a, 0, out, 0, 8)
        for (i in 0 until n) System.arraycopy(b[i], 0, out, 8 + i * 8, 8)
        return out
    }

    private companion object {
        const val RAW_CODEC = 0x55L
        const val DAG_PB_CODEC = 0x70L
    }
}
