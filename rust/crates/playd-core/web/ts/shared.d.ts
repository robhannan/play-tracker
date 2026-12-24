// Types shared by the page scripts (no output). Each .ts here is a classic script: its top-level names are global, so they must not repeat.

/** A game's source key on the wire. */
type KeyRef = { source: string; source_game_id: string };

type ArtOption = { image: string; width?: number; height?: number; full?: string };

/** The answer of [post]: whether the status was 2xx, and the JSON body (an `error` on failure). */
type PostResult = { ok: boolean; j: { error?: string; html?: string; images?: ArtOption[]; shown?: string; url?: string; more?: boolean; next?: number | null; total?: number; stored?: number; svg?: string | null; address?: string; link?: string; code?: string; minutes?: number; zone?: string; rebuilt?: boolean } };

/** The phone app's bridge (ReportActivity.kt `Bridge`), only inside its WebView: shares or saves an image given as base64. */
interface Window { PlaydApp?: { share(data: string, name: string, title: string): void; save(data: string, name: string): void } }
