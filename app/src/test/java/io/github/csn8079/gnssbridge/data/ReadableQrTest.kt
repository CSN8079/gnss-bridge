package io.github.csn8079.gnssbridge.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.UUID

class ReadableQrTest {
    @Test
    fun everyPairingCodeReadsBackWithZxing() {
        val random = Random(20261215L)
        repeat(60) {
            val content = pairingLink(UUID.randomUUID().toString(), "%06d".format(random.nextInt(1_000_000)))
            val matrix = ReadableQr.encode(content)
            assertNotNull(content, matrix)
            assertTrue("zxing cannot read its own code for $content", ReadableQr.readsBack(matrix!!, content))
        }
    }

    @Test
    fun thePlainWriterMakesCodesThatZxingItselfCannotFind() {
        // The first pairing code the app showed on the emulator. zxing's automatic mask choice
        // produces a code its own detector does not find at screen size, so the tablet's scanner
        // (zxing too) would never read it. Should this stop failing after a zxing upgrade,
        // ReadableQr's read-back is merely redundant.
        val content = pairingLink("8703a896-f979-4dc3-a9c2-c9ecfab8caf9", "029458")
        val plain = QRCodeWriter().encode(
            content,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.MARGIN to 2,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
        assertFalse(ReadableQr.readsBack(plain, content))
        assertTrue(ReadableQr.readsBack(ReadableQr.encode(content)!!, content))
    }

    @Test
    fun givesUpOnContentThatDoesNotFit() {
        assertNull(ReadableQr.encode("x".repeat(3_000)))
    }

    private fun pairingLink(senderId: String, pin: String) =
        "gnssbridge://pair?i=$senderId&a=10.0.2.16%3A47890&p=$pin"
}
