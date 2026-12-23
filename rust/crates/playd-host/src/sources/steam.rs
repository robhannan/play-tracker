//! `SteamSource.kt` (WP16 R5b): the Web API (official). `GetOwnedGames` once a day and on the first run (the full list),
//! otherwise one small `GetRecentlyPlayedGames`, which updates the totals of the games it lists. The key is in the URL, so
//! URLs are never logged and errors carry only a status or exception class.
use super::{key, not_set};
use crate::collect::{CollectError, RemoteSource, SourceContext};
use playd_core::http::{HttpRequest, HttpResult, url_encode};
use playd_core::json::{JsonObject, OrgJson};
use playd_core::sources::{Diff, steam};
use playd_core::zone::Instant;

/// `FULL_EVERY`: a little under 24 h so the hourly job's drift doesn't push the daily fetch to every 25 hours.
pub const FULL_EVERY_SECONDS: i64 = 23 * 3600;

/// `SteamSource`; `steam_id` is the SteamID64 saved in Settings (not a secret).
pub struct SteamSource {
    pub steam_id: String,
}

/// `Duration.between(from, to) >= seconds`.
fn at_least(from: Instant, to: Instant, seconds: i64) -> bool {
    let d =
        (i128::from(to.second) - i128::from(from.second)) * 1_000_000_000 + i128::from(to.nano) - i128::from(from.nano);
    d >= i128::from(seconds) * 1_000_000_000
}

impl RemoteSource for SteamSource {
    fn name(&self) -> &'static str {
        steam::SOURCE
    }

    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let key = key(ctx, "steam.apikey");
        if key.is_empty() {
            return Err(not_set("steam.apikey"));
        }
        if self.steam_id.is_empty() {
            return Err(CollectError::Source(
                "steam id not set (Settings, Accounts and keys)".into(),
            ));
        }
        let now = ctx.now();
        let owned_at = state
            .as_ref()
            .map(|s| s.opt_string_or("owned_at", ""))
            .filter(|s| !s.is_empty())
            .and_then(|s| Instant::parse(&s));
        let full_due = owned_at.is_none_or(|o| at_least(o, now, FULL_EVERY_SECONDS));
        let endpoint = if full_due {
            "GetOwnedGames"
        } else {
            "GetRecentlyPlayedGames"
        };
        let extra = if full_due {
            "&include_appinfo=1&include_played_free_games=1"
        } else {
            ""
        };
        let url = format!(
            "https://api.steampowered.com/IPlayerService/{endpoint}/v1/?key={}&steamid={}&format=json{extra}",
            url_encode(&key),
            url_encode(&self.steam_id)
        );
        let body = match ctx.http.request(&HttpRequest::get(url)) {
            HttpResult::Ok { body, .. } => body,
            HttpResult::RateLimited { .. } => return Err(CollectError::Source("steam rate limited (429)".into())),
            HttpResult::Failure { status, .. } => {
                let hint = if status == 401 || status == 403 {
                    " (key rejected?)"
                } else {
                    ""
                };
                return Err(CollectError::Source(format!("steam HTTP {status}{hint}")));
            }
            HttpResult::NetworkError { what } => {
                return Err(CollectError::Source(format!("steam network error ({what})")));
            }
        };
        let games = steam::parse_games(&body).map_err(|e| {
            if e.0 == steam::APPID_NOT_A_NUMBER {
                // Kotlin's `getLong` throws a JSONException, which the source doesn't catch.
                CollectError::Unexpected("JSONException".into())
            } else {
                CollectError::Source("steam response not understood".into())
            }
        })?;
        if full_due && games.is_empty() {
            return Err(CollectError::Source(
                "steam returned no games (profile game details private?)".into(),
            ));
        }
        ctx.log(&format!("steam: {endpoint}, {} games", games.len()));
        for h in steam::art_hints(&games) {
            ctx.art.add(h);
        }
        let owned = full_due.then(|| now.iso());
        Ok(steam::diff(&games, state.as_ref(), now, owned.as_deref()))
    }
}
