# API suite (R4, not written yet)

The black-box suite of WP16 step R4 goes here: one request script, run against the Kotlin and the Rust server on copies of the same
database, covering every route in section 4.4 of `docs/PLAN.md`, each auth case (bearer, phone token, cookie, CSRF, same-origin), each
limit (411, 413, 1 MB, 5000 rows), and the database after each write. The same suite then guards the Rust server alone.

Use the hand-made database of `../derive/handmade` (observations, then `seed/`) and the fixed clock and token in `../pages/context.json`,
so the answers can be compared with the page corpus. Compare as `../README.md` says: tables as sorted rows, JSON parsed, HTML byte for byte
after replacing only the nonce and the CSRF value.
