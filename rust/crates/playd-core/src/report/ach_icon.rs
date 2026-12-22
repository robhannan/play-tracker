//! `report/AchIcon.kt`: one achievement's icon in a list. Only an allowed image host ever reaches `src`.

use super::html::{Push, esc};
use crate::art::urls;

pub const SIZE: i32 = 28;
pub const ON_ERROR: &str = "var ph=document.createElement('span');ph.className=this.className+' ph';ph.setAttribute('aria-hidden','true');this.replaceWith(ph)";

pub fn img(sb: &mut String, icon: Option<&str>, icon_locked: Option<&str>, earned: bool) {
    let grey = !earned && urls::normalize(icon_locked).is_some();
    let url =
        urls::normalize(if earned || !grey { icon } else { icon_locked }).or_else(|| urls::normalize(icon_locked));
    let Some(url) = url else {
        sb.a(r#"<span class="ai ph" aria-hidden="true"></span>"#);
        return;
    };
    sb.a("<img class=\"ai")
        .a(if !earned && !grey { " lk" } else { "" })
        .a("\" src=\"")
        .a(esc(&url));
    sb.a("\" width=\"")
        .a(SIZE.to_string())
        .a("\" height=\"")
        .a(SIZE.to_string());
    sb.a("\" alt=\"\" loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"")
        .a(ON_ERROR)
        .a("\">");
}

pub const CSS: &str = r#"
.ai{width:28px;height:28px;flex:none;border-radius:6px;border:1px solid var(--border);background:var(--border);object-fit:cover;display:inline-block;vertical-align:middle}
.ai.lk{filter:grayscale(1);opacity:.5}.ai.ph{background:var(--raised);border-style:dashed}
"#;
