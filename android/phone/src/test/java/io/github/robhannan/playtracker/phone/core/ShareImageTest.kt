package io.github.robhannan.playtracker.phone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ShareImageTest {
    private fun b64(vararg bytes: Int) = Base64.getEncoder().encodeToString(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test fun jpegAndPngAreAcceptedWithACleanName() {
        val jpeg = ShareImage.parse(b64(0xFF, 0xD8, 0xFF, 0xE0, 1, 2), "Playd-ELDEN-RING.jpg")!!
        assertEquals("image/jpeg", jpeg.mime)
        assertEquals("Playd-ELDEN-RING.jpg", jpeg.fileName)
        assertEquals(6, jpeg.bytes.size)
        val png = ShareImage.parse(b64(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0), "card.png")!!
        assertEquals("image/png", png.mime)
        assertEquals("card.png", png.fileName)
    }

    @Test fun anythingElseIsRefused() {
        assertNull(ShareImage.parse(null, "a"))
        assertNull(ShareImage.parse("", "a"))
        assertNull(ShareImage.parse("not base64!", "a"))
        assertNull(ShareImage.parse(b64('<'.code, 's'.code, 'v'.code, 'g'.code), "a.svg"))
        assertNull(ShareImage.parse(b64(0xFF, 0xD8), "short"))
        // Over the cap without decoding it.
        assertNull(ShareImage.parse("A".repeat((ShareImage.MAX_BYTES / 3 + 2) * 4), "big"))
    }

    @Test fun namesKeepOnlyPlainCharacters() {
        assertEquals("Playd", ShareImage.baseName(null))
        assertEquals("Playd", ShareImage.baseName("../..//.jpg"))
        assertEquals("etc-passwd", ShareImage.baseName("../../etc/passwd.x"))
        assertEquals("Playd-Pok-mon", ShareImage.baseName("Playd-Pokémon.jpg"))
        assertEquals(60, ShareImage.baseName("x".repeat(200)).length)
        assertTrue(ShareImage.isSafeFileName("Playd-Hades.jpg"))
        assertFalse(ShareImage.isSafeFileName("../Playd.jpg"))
        assertFalse(ShareImage.isSafeFileName("Playd.svg"))
    }
}
