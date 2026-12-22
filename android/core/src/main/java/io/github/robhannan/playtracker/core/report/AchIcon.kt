// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.report.Html.esc

/**
 * One achievement's icon in a list (no `android.*`). The address was validated when stored ([ArtUrls.icon]) and is checked again here, so only an allowed image
 * host ever reaches `src` (the CSP lists the same hosts). Earned: the icon. Not earned: Steam's grey variant when there is one, else the icon greyed by CSS.
 * No icon: an empty rounded box of the same size, so rows stay aligned and nothing broken shows. Images are lazy, undecorated (`alt=""`) and send no referrer.
 */
object AchIcon {
    const val SIZE = 28
    const val ON_ERROR = "var ph=document.createElement('span');ph.className=this.className+' ph';ph.setAttribute('aria-hidden','true');this.replaceWith(ph)"

    fun img(sb: StringBuilder, icon: String?, iconLocked: String?, earned: Boolean) {
        val grey = !earned && ArtUrls.normalize(iconLocked) != null
        val url = ArtUrls.normalize(if (earned || !grey) icon else iconLocked) ?: ArtUrls.normalize(iconLocked)
        if (url == null) { sb.append("<span class=\"ai ph\" aria-hidden=\"true\"></span>"); return }
        sb.append("<img class=\"ai").append(if (!earned && !grey) " lk" else "").append("\" src=\"").append(esc(url)).append("\" width=\"").append(SIZE).append("\" height=\"").append(SIZE)
            .append("\" alt=\"\" loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"$ON_ERROR\">")
    }

    const val CSS = """
.ai{width:28px;height:28px;flex:none;border-radius:6px;border:1px solid var(--border);background:var(--border);object-fit:cover;display:inline-block;vertical-align:middle}
.ai.lk{filter:grayscale(1);opacity:.5}.ai.ph{background:var(--raised);border-style:dashed}
"""
}
