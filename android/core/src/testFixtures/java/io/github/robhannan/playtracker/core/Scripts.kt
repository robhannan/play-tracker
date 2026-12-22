package io.github.robhannan.playtracker.core

/**
 * True when the page script [js] contains [part], ignoring whitespace and quote style: the scripts are TypeScript compiled by `tsc`
 * (src/main/ts), whose output formatting is not ours, so tests name the code as `a==='igpin'` and match it however it is laid out.
 */
fun scriptHas(js: String, part: String): Boolean {
    fun norm(s: String) = s.replace(Regex("\\s+"), "").replace('"', '\'')
    return norm(js).contains(norm(part))
}
