// An IGDB id (a number) or slug (from an igdb.com/games/<slug> address); 0 when it is neither (core/igdb/Igdb.kt checks the same on the server).
function igid(text: string): number | string {
  const s = text.trim();
  if (/^\d{1,10}$/.test(s)) {
    const n = parseInt(s, 10);
    return n > 0 ? n : 0;
  }
  const m = /^(?:https?:\/\/)?(?:www\.)?igdb\.com\/games\/([A-Za-z0-9][A-Za-z0-9-]{0,99})(?:[\/?#].*)?$/i.exec(s);
  return m ? m[1].toLowerCase() : 0;
}
