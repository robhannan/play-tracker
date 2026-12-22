//! Decorative illustrations from ReplayArt.kt and ReplayPage.kt.
use super::{brand, platform_icons};
pub const ORBIT: &str = r##"<svg class="orbit" viewBox="-180 -115 360 230" fill="none" stroke="currentColor">
            <g transform="rotate(-18)">
                <ellipse rx="174" ry="64" opacity=".35"/>
                <ellipse rx="155" ry="79" opacity=".7"/>
                <circle cx="-155" r="5" fill="currentColor"/>
                <circle cx="174" r="3" fill="white"/>
            </g>
            <path fill="white" stroke="none" d="M-106-90q0 18 15 18-15 0-15 18 0-18-15-18 15 0 15-18M108 34q0 25 21 25-21 0-21 25 0-25-21-25 21 0 21-25"/>
        </svg>"##;
pub const STARS: &str = r##"<svg class="stars" viewBox="0 0 240 100" fill="currentColor">
            <path d="M34 10Q34 26 48 26Q34 26 34 42Q34 26 20 26Q34 26 34 10M195 46Q195 67 214 67Q195 67 195 88Q195 67 176 67Q195 67 195 46"/>
            <circle cx="54" cy="75" r="3"/><circle cx="184" cy="18" r="4"/><circle cx="226" cy="39" r="2"/><circle cx="13" cy="57" r="2"/>
        </svg>"##;
pub const SAVE: &str = r##"<button class="save" type="button" data-year="{year}" aria-label="Download Replay card as PNG" title="Download Replay card as PNG">
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M12 3v12m-5-5 5 5 5-5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/></svg></button></div>"##;
pub const CROWN: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M19 69 9 28 32 45 50 15 68 45 91 28 81 69Z M24 82H76"/><path d="M50 45V56M45 50H55"/></svg>"##;
pub const SUN: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><circle cx="50" cy="50" r="24"/><path d="M50 5V14M50 86V95M5 50H14M86 50H95M18 18L25 25M75 75L82 82M18 82L25 75M75 25L82 18"/></svg>"##;
pub const MOON: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M79 69A38 38 0 0 1 37 10 41 41 0 1 0 79 69Z"/><path fill="currentColor" stroke="none" d="M68 8Q68 30 48 30Q68 30 68 52Q68 30 88 30Q68 30 68 8"/></svg>"##;
pub fn dial(days: usize, total: usize) -> String {
    let percent = crate::json::java_double_string(days as f64 * 100. / total.max(1) as f64);
    format!(
        r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><circle cx="50" cy="50" r="43" opacity=".24"/>
            <circle class="sweep" cx="50" cy="50" r="43" pathLength="100" stroke-dasharray="{percent} 100" transform="rotate(-90 50 50)"/>
            <circle cx="50" cy="50" r="33" stroke-dasharray="1 7.64" stroke-width="3"/>
            <path d="M50 29V50L65 59"/></svg>"##
    )
}

pub fn calendar(day: u8) -> String {
    format!(
        r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><rect x="10" y="18" width="80" height="72" rx="12"/>
        <path d="M10 38H90M30 9V26M70 9V26"/>
        <text x="50" y="78" fill="currentColor" stroke="none" text-anchor="middle" font-size="42" font-weight="900">{day}</text></svg>"##
    )
}
const OWL: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M14 13 32 24Q50 17 68 24L86 13V53Q86 81 50 92 14 81 14 53Z"/>
            <circle cx="35" cy="46" r="12"/><circle cx="65" cy="46" r="12"/>
            <path d="M35 46H35.2M65 46H65.2M44 63L50 70L56 63"/></svg>"##;

const DEVOTEE: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M50 87 15 52C-6 24 29 1 50 28 71 1 106 24 85 52Z"/><path d="M34 38V52M27 45H41M62 49H62.1M72 40H72.1"/></svg>"##;

const EXPLORER: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><circle cx="50" cy="50" r="42"/><path d="M71 29 57 57 29 71 43 43Z"/><path fill="currentColor" d="M71 29 57 57 43 43Z"/></svg>"##;

const WEEKENDER: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M8 61H92M21 74H79M37 87H63M24 61A26 26 0 0 1 76 61M50 10V20M15 25L22 32M85 25L78 32"/></svg>"##;

const STREAKER: &str = r##"<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"><path d="M56 6 16 58H45L39 94 84 40H54Z"/></svg>"##;

pub fn persona(key: &str, platform: &str) -> String {
    match key {
        "owl" => OWL.into(),
        "devotee" => DEVOTEE.into(),
        "explorer" => EXPLORER.into(),
        "weekender" => WEEKENDER.into(),
        "streaker" => STREAKER.into(),
        "lark" => SUN.into(),
        "finisher" => brand::PLAYD_COMPLETED.into(),
        "sampler" => brand::PLAYD_COLLECTION.into(),
        "loyal" => {
            let mark = platform_icons::use_icon(platform);
            if mark.is_empty() {
                brand::PLAYD_REPLAY.into()
            } else {
                mark
            }
        }
        _ => brand::PLAYD_REPLAY.into(),
    }
}
