// A SteamGridDB game id from an id or a steamgriddb.com/game/<id> address; 0 when it is neither (core/art/Sgdb.kt checks the same on the server).
function sgid(text: string): number {
  const s = text.trim();
  const m = /^\d{1,10}$/.test(s) ? [s, s] : /^(?:https?:\/\/)?(?:www\.)?steamgriddb\.com\/game\/(\d{1,10})(?:[\/?#].*)?$/i.exec(s);
  const n = m ? parseInt(m[1], 10) : 0;
  return n > 0 ? n : 0;
}
