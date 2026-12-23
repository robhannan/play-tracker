//! Text for the console screens: word wrapping and colours. Pure, so it is tested on the Mac.
//!
//! libctru's console is 50 columns on the top screen and 40 on the bottom one, and wraps mid-word on its own. Its ANSI
//! support: SGR 0 (reset), 2 (faint), 7 (reverse), 30–37 and 40–47 (libctru's colored-text example), plus the bold and
//! bright flags of libctru 2.7's `console.h` (SGR 1); cursor positioning `ESC[row;colH`. Only those are used here.

pub const TOP_WIDTH: usize = 50;
pub const BOTTOM_WIDTH: usize = 40;

/// How a piece of text should look.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Tone {
    Plain,
    /// Something worked: green.
    Good,
    /// Something for the user to do (clock, pairing, names): yellow.
    Warn,
    /// Something failed: red.
    Bad,
    /// A number worth noticing: bold (bright).
    Strong,
}

const RESET: &str = "\x1b[0m";

/// `text` in `tone`'s colour, reset after.
pub fn paint(tone: Tone, text: &str) -> String {
    let code = match tone {
        Tone::Plain => return text.to_string(),
        Tone::Good => "32",
        Tone::Warn => "33",
        Tone::Bad => "31",
        Tone::Strong => "1",
    };
    format!("\x1b[{code}m{text}{RESET}")
}

/// The title bar: white on magenta (the console's nearest to Playd's purple), padded to the full width. Starts at the
/// top-left corner and leaves the cursor at the start of row 3, so the console's own wrap never decides the layout.
pub fn title_bar(title: &str, width: usize) -> String {
    let mut line: String = format!(" {title}").chars().take(width).collect();
    let pad = width - line.chars().count();
    line.extend(std::iter::repeat_n(' ', pad));
    format!("\x1b[1;1H\x1b[37;45m{line}{RESET}\x1b[3;1H")
}

/// `text` as lines of at most `width` characters, broken at spaces; a word longer than a line is cut. Line breaks in
/// `text` are kept (an empty line stays empty).
pub fn wrap(text: &str, width: usize) -> Vec<String> {
    let width = width.max(1);
    let mut out = Vec::new();
    for paragraph in text.split('\n') {
        let mut line = String::new();
        let mut len = 0;
        for word in paragraph.split(' ').filter(|w| !w.is_empty()) {
            let mut word: Vec<char> = word.chars().collect();
            if len > 0 && len + 1 + word.len() <= width {
                line.push(' ');
                line.extend(&word);
                len += 1 + word.len();
                continue;
            }
            if len > 0 {
                out.push(std::mem::take(&mut line));
            }
            while word.len() > width {
                out.push(word.drain(..width).collect());
            }
            line.extend(&word);
            len = word.len();
        }
        out.push(line);
    }
    out
}

/// The tone of an error message from the flow: yellow when the user can fix it here (clock, pairing, Wi-Fi), red
/// otherwise.
pub fn error_tone(message: &str) -> Tone {
    const FIXABLE: [&str; 6] = [
        "Not paired",
        "Set the date and time",
        "Wi-Fi is off",
        "Not connected",
        "pair again",
        "Too many tries",
    ];
    if FIXABLE.iter().any(|f| message.contains(f)) {
        Tone::Warn
    } else {
        Tone::Bad
    }
}

/// The tone of a line of the check screen (Y).
pub fn check_tone(line: &str) -> Tone {
    if line.contains("FAILED") {
        Tone::Bad
    } else if line.ends_with(" ok") || line.contains(": ok") || line.ends_with("Connected") && !line.contains("Not") {
        Tone::Good
    } else if line.starts_with("History:") || line.starts_with("Names:") {
        Tone::Plain
    } else {
        Tone::Warn
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wraps_at_spaces_and_cuts_only_words_longer_than_a_line() {
        assert_eq!(wrap("one two three", 7), ["one two", "three"]);
        assert_eq!(wrap("one two three", 13), ["one two three"]);
        assert_eq!(wrap("abcdefghij kl", 4), ["abcd", "efgh", "ij", "kl"]);
        assert_eq!(wrap("ab abcdefghij", 4), ["ab", "abcd", "efgh", "ij"]);
        assert_eq!(wrap("a  b", 10), ["a b"]);
        assert_eq!(wrap("first\n\nsecond", 40), ["first", "", "second"]);
        assert_eq!(wrap("", 40), [""]);
        // Characters, not bytes.
        assert_eq!(wrap("Uploading… 例のゲーム", 10), ["Uploading…", "例のゲーム"]);
    }

    #[test]
    fn real_messages_fit_the_bottom_screen() {
        let m = "Wrong or expired code: get a new one in Playd (Settings, This server, or the SHIELD's status screen) \
                 and try again.";
        let lines = wrap(m, BOTTOM_WIDTH);
        assert!(lines.iter().all(|l| l.chars().count() <= BOTTOM_WIDTH), "{lines:?}");
        assert_eq!(lines.join(" "), m);
        assert_eq!(lines[0], "Wrong or expired code: get a new one in");
    }

    #[test]
    fn colours_and_the_title_bar() {
        assert_eq!(paint(Tone::Good, "ok"), "\x1b[32mok\x1b[0m");
        assert_eq!(paint(Tone::Plain, "x"), "x");
        let bar = title_bar("Playd for 3DS 0.1.0", TOP_WIDTH);
        assert!(bar.starts_with("\x1b[1;1H\x1b[37;45m Playd for 3DS 0.1.0 "));
        let inside = bar
            .split("\x1b[37;45m")
            .nth(1)
            .unwrap()
            .split("\x1b[0m")
            .next()
            .unwrap();
        assert_eq!(inside.chars().count(), TOP_WIDTH);
        assert!(bar.ends_with("\x1b[0m\x1b[3;1H"));
    }

    #[test]
    fn tones_of_messages_and_check_lines() {
        assert_eq!(error_tone("Not paired yet: press X to pair with Playd."), Tone::Warn);
        assert_eq!(
            error_tone("… the clock went back. Set the date and time in System Settings …"),
            Tone::Warn
        );
        assert_eq!(
            error_tone("Playd refused this 3DS (401): press X to pair again."),
            Tone::Warn
        );
        assert_eq!(
            error_tone("Playd answered 500: boom. Nothing is lost: try again later."),
            Tone::Bad
        );
        assert_eq!(check_tone("Clock: 2026-12-23 10:00 ok"), Tone::Good);
        assert_eq!(check_tone("Wi-Fi: Connected"), Tone::Good);
        assert_eq!(check_tone("Wi-Fi: NotConnected"), Tone::Warn);
        assert_eq!(check_tone("Wi-Fi: Off"), Tone::Warn);
        assert_eq!(check_tone("Clock: The clock says 2011-01-01 00:00. Set …"), Tone::Warn);
        assert_eq!(check_tone("History: FAILED ptm:play (0x…)"), Tone::Bad);
        assert_eq!(check_tone("History: 19842 events via ptm:play"), Tone::Plain);
        assert_eq!(check_tone("Save data: ok, no state yet"), Tone::Good);
    }
}
