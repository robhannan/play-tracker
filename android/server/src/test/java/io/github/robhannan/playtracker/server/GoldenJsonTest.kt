package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.server.golden.GoldenJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The golden corpus's JSON text (WP16 R0) is canonical: sorted keys whatever org.json's map order, the same bytes every run. */
class GoldenJsonTest {
    private data class Item(val name: String, val count: Int, val rarity: Double?, val tags: List<String>)

    @Test fun keysAreSortedAndValuesPlain() {
        val o = JSONObject().put("zeta", 1).put("alpha", JSONObject.NULL).put("mid", JSONObject().put("b", true).put("a", 2.5))
        assertEquals("""{"alpha":null,"mid":{"a":2.5,"b":true},"zeta":1}""", GoldenJson.write(o, 0))
        assertEquals("{\n  \"a\": [\n    1,\n    2.0\n  ]\n}", GoldenJson.write(mapOf("a" to listOf(1, 2.0))))
    }

    @Test fun dataClassesBecomeTheirFields() {
        assertEquals("""{"count":3,"name":"Crowned","rarity":null,"tags":["story"]}""", GoldenJson.write(Item("Crowned", 3, null, listOf("story")), 0))
    }

    @Test fun stringsEscapeOnlyWhatJsonNeeds() {
        assertEquals("\"™ é \\\"q\\\" \\\\ \\n \\u0001 \\u2028\"", GoldenJson.write("™ é \"q\" \\ \n \u0001 \u2028", 0))
        assertEquals("{\"a\":1}\n{\"a\":2}\n", GoldenJson.lines(listOf(mapOf("a" to 1), mapOf("a" to 2))))
    }
}
