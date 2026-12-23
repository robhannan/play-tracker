//! `WebScripts`: one constant per page script of `web/ts/`, the compiler's output byte for byte (`build.rs` runs
//! `tsc`). `game-header.ts` is
//! [`GAME_HEADER`]; `.d.ts` files emit nothing.

include!(concat!(env!("OUT_DIR"), "/web_scripts.rs"));
