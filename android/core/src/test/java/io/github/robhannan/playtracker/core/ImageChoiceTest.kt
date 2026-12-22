package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.*
import io.github.robhannan.playtracker.core.report.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ImageChoiceTest {
    private val now = Instant.parse("2026-12-19T10:00:00Z")
    private val key = KeyRef("steam", "620")
    private val original = GameArt(
        sgdb = SgdbInfo(42, "Portal 2", false),
        match = SgdbMatchInfo(key.source, key.sourceGameId, ArtStatus.OK, 42, "Portal 2"),
        logo = ArtRef("original", 500, 100),
    )

    private fun options(role: ArtRole): List<ImageChoice> {
        val file = when (role) {
            ArtRole.POSTER -> "grids"
            ArtRole.LOGO -> "logos"
            ArtRole.ICON -> "icons"
            ArtRole.BACKDROP -> "heroes"
            ArtRole.LANDSCAPE -> return listOf(ImageChoice(42, role, ArtRef("https://cdn2.steamgriddb.com/thumb/wide.jpg", 920, 430)))
        }
        val items = SgdbParse.images(javaClass.getResource("/sgdb/$file-portal2.json")!!.readText())!!
        return SgdbPick.options(42, role, items)
    }

    @Test fun eachRoleRoundTripsThroughSaveAndRestoreAndResetsIndependently() {
        val choices = ArtRole.entries.associateWith { options(it).first() }
        val observations = choices.values.flatMap { choice ->
            val body = choice.payload().put("keys", JSONArray().put(key.toJson()))
            val parsed = Resolve.parseArt(body.toString())
            assertEquals(choice, parsed.imageChoice)
            parsed.imageChoice!!.observations(parsed.keys, now)
        }
        val saved = ImageChoices()
        Observation.parseRestore(Observation.toJsonArray(observations).toString()).forEach { saved.add(it.payload) }
        val art = saved.applyTo(original)
        assertEquals(ArtRole.entries.toSet(), art.customRoles)
        assertEquals(choices[ArtRole.POSTER]!!.ref, art.poster)
        assertTrue(art.poster!!.large!!.contains("/grid/"))
        assertEquals(choices[ArtRole.LOGO]!!.ref, art.logo)
        assertEquals(choices[ArtRole.ICON]!!.ref, art.icon)
        assertEquals(choices[ArtRole.BACKDROP]!!.ref, art.backdrop)
        assertEquals(choices[ArtRole.LANDSCAPE]!!.ref!!.src, art.wideImages.first())
        saved.add(ImageChoice(42, ArtRole.LOGO).observations(listOf(key), now).single().payload)
        assertEquals(art.copy(logo = original.logo, customRoles = art.customRoles - ArtRole.LOGO), saved.applyTo(original))
        assertEquals(original, ImageChoices().applyTo(original))
    }

    @Test fun rejectsMismatchedHostsRolesAndFullSizeUrls() {
        val poster = options(ArtRole.POSTER).first()
        assertNull(ImageChoice.parse(poster.payload().put("role", "logo")))
        assertNull(ImageChoice.parse(poster.payload().put("image", "https://example.org/thumb/image.jpg")))
        assertNull(ImageChoice.parse(poster.payload().put("full", "https://example.org/grid/image.jpg")))
        assertNull(ImageChoice.parse(poster.payload().put("height", -1)))
        assertNull(ImageChoice.parse(poster.payload().put("image", "backdrop")))
        assertNull(ImageChoice.parse(poster.payload().put("role", "unknown")))
    }

    @Test fun savedGamesOfferOnlyApplicableRolesAndShowTheChosenPosterOnStartPlaying() {
        val entry = WantToPlay("Portal 2", true, 620, "co123")
        val art = original.copy(match = original.match!!.copy(source = entry.pageKey.source, sourceGameId = entry.pageKey.sourceGameId))
        val saved = ImageChoices()
        saved.add(options(ArtRole.POSTER).first().observations(listOf(entry.pageKey), now).single().payload)
        val selected = saved.applyTo(art)
        val page = GamePage.render(entry.detail(now, null, selected), "csrf")
        for (role in listOf("poster", "backdrop", "logo")) assertTrue(page.contains("data-role=\"$role\""))
        for (role in listOf("landscape", "icon")) assertFalse(page.contains("data-role=\"$role\""))
        assertTrue(page.contains("start|620"))
        val poster = saved.poster(entry.pageKey, 42)!!
        val data = ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            wantedGames = listOf(entry), savedPosters = mapOf(entry.pageKey to poster))
        assertTrue(Html.render(data, "csrf").contains(poster.src))
    }
}
