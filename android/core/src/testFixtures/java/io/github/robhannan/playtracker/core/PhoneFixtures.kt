package io.github.robhannan.playtracker.core

/** Shared by the core and app tests. */
object PhoneFixtures {
    /** What the phone app POSTs for two sessions (phone/core/Wire.kt): fixed key order, whole-second UTC times, no `via`. */
    const val PHONE_BATCH = """[{"source":"android","kind":"session","observed_at":"2026-12-15T20:06:00Z","source_game_id":"com.example.puzzle","title":"Puzzle \"Quest\"","platform":"android","payload":{"start":"2026-12-15T20:00:00Z","end":"2026-12-15T20:06:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000001"},{"source":"android","kind":"session","observed_at":"2026-12-15T21:30:00Z","source_game_id":"com.example.racer","title":"Racer","platform":"android","payload":{"start":"2026-12-15T21:00:00Z","end":"2026-12-15T21:30:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000002"}]"""
}
