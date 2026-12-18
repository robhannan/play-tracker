package io.github.robhannan.playtracker.phone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportLinkTest {
    private val t = "0123456789abcdef".repeat(4)

    @Test fun theTvLinksParseToTheirOriginAndToken() {
        assertEquals(ReportLink("http://shield.tail1234.ts.net:8473", t), ReportLink.parse("http://shield.tail1234.ts.net:8473/?t=$t"))
        assertEquals(ReportLink("http://192.168.1.40:8473", t), ReportLink.parse("  http://192.168.1.40:8473/?t=$t\n"))
        assertEquals("http://192.168.1.40:8473/?t=$t", ReportLink.parse("http://192.168.1.40:8473/?t=$t")!!.signInUrl)
    }

    @Test fun anythingElseIsRefused() {
        for (bad in listOf(
            "https://shield.tail1234.ts.net:8473/?t=$t",          // the receiver is plain HTTP
            "http://example.com:8473/?t=$t",                      // not a private address or Tailscale name
            "http://8.8.8.8:8473/?t=$t",
            "http://shield.tail1234.ts.net/?t=$t",                // no port
            "http://192.168.1.40:8473/game/x?t=$t",               // not the report's front page
            "http://192.168.1.40:8473?t=$t",
            "http://192.168.1.40:8473/?t=$t&x=1",
            "http://192.168.1.40:8473/?x=1&t=$t",
            "http://192.168.1.40:8473/?t=${t.uppercase()}",
            "http://192.168.1.40:8473/?t=${t.drop(1)}",
            "http://192.168.1.40:8473/?t=$t#x",
            "http://user@192.168.1.40:8473/?t=$t",
            "http://192.168.1.40:8473/",
            "playd-pair://pair?h=192.168.1.40&p=8473&t=$t",
            "",
            "not a link",
        )) assertNull(bad, ReportLink.parse(bad))
    }

    @Test fun onlyTheSameSchemeHostAndPortStayInTheReport() {
        val o = "http://shield.tail1234.ts.net:8473"
        assertTrue(ReportLink.sameOrigin(o, "$o/"))
        assertTrue(ReportLink.sameOrigin(o, "$o/game/steam%7C620"))
        assertFalse(ReportLink.sameOrigin(o, "https://shield.tail1234.ts.net:8473/"))
        assertFalse(ReportLink.sameOrigin(o, "http://shield.tail1234.ts.net:8474/"))
        assertFalse(ReportLink.sameOrigin(o, "http://shield.tail1234.ts.net.evil.com:8473/"))
        assertFalse(ReportLink.sameOrigin(o, "http://x@shield.tail1234.ts.net:8473/"))
        assertFalse(ReportLink.sameOrigin(o, "https://store.steampowered.com/app/620"))
        assertFalse(ReportLink.sameOrigin(o, "javascript:alert(1)"))
    }
}
