//! A small backtracking matcher for the Java regexes of `core/ach/` (no regex crate in WP16's list, and Story's rules use
//! lookbehind, lazy quantifiers and negative lookahead, which a linear-time engine would not have anyway).
//!
//! It gives `java.util.regex.Pattern`'s meanings on JDK 17 (the Kotlin server's runtime) for the syntax those patterns use:
//! - literals, `.`, `^`, `$`, `|`, groups `(…)`, `(?:…)`, lookaround `(?=…)`, `(?!…)`, `(?<=…)`, `(?<!…)`, a leading `(?i)`;
//! - quantifiers `*`, `+`, `?`, `{m}`, `{m,}`, `{m,n}`, each greedy or lazy (`?` after it);
//! - classes `[…]`, `[^…]` with ranges and `\s \S \d \D \w \W \p{L} \p{N}` inside or outside;
//! - `\b`, `\B`, and any other escaped character as itself.
//!
//! Meanings that differ from Rust's: `\s`, `\d` and `\w` are ASCII only; `\p{L}` and `\p{N}` are the Unicode categories;
//! `\b` is JDK 17's (a word character is `Character.isLetterOrDigit` or `_`, so `é` is one; JDK 19 and later and Android's
//! ICU use other rules); `.` stops at line terminators; `$` also matches before a final line terminator; case folding
//! (`IGNORE_CASE`, `(?i)`) is ASCII only. Positions are code points, as Java's matcher steps over surrogate pairs.

use crate::text::{is_letter, is_letter_or_digit, is_mark, is_number};
use std::cell::RefCell;

/// A compiled pattern.
#[derive(Clone, Debug)]
pub struct Regex {
    root: Node,
    groups: usize,
    ci: bool,
}

/// A match: the whole span and each group's text (`None` when the group did not take part).
#[derive(Clone, Debug, PartialEq)]
pub struct Match {
    pub start: usize,
    pub end: usize,
    groups: Vec<Option<String>>,
}

impl Match {
    /// Kotlin's `groupValues[n]`: the group's text, `""` when it did not take part.
    pub fn group(&self, n: usize) -> &str {
        self.groups.get(n).and_then(|g| g.as_deref()).unwrap_or("")
    }
}

#[derive(Clone, Debug)]
enum Node {
    Empty,
    Char(char),
    Any,
    Class(Box<Class>),
    Start,
    End,
    WordBoundary(bool),
    Group(Box<Node>, Option<usize>),
    Alt(Vec<Node>),
    Cat(Vec<Node>),
    Repeat {
        node: Box<Node>,
        min: u32,
        max: u32,
        greedy: bool,
    },
    Look {
        node: Box<Node>,
        behind: bool,
        negate: bool,
        max_len: usize,
    },
}

#[derive(Clone, Debug)]
struct Class {
    negate: bool,
    items: Vec<Item>,
}

#[derive(Clone, Copy, Debug)]
enum Item {
    Range(char, char),
    Space(bool),
    Digit(bool),
    Word(bool),
    Letter,
    Number,
}

const INF: u32 = u32::MAX;

fn is_java_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r')
}

fn is_ascii_word(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}

fn is_line_terminator(c: char) -> bool {
    matches!(c, '\n' | '\r' | '\u{85}' | '\u{2028}' | '\u{2029}')
}

impl Item {
    fn has(self, c: char, ci: bool) -> bool {
        match self {
            Item::Range(lo, hi) => {
                let r = |x: char| lo <= x && x <= hi;
                r(c) || (ci && c.is_ascii() && (r(c.to_ascii_uppercase()) || r(c.to_ascii_lowercase())))
            }
            Item::Space(yes) => is_java_space(c) == yes,
            Item::Digit(yes) => c.is_ascii_digit() == yes,
            Item::Word(yes) => is_ascii_word(c) == yes,
            Item::Letter => is_letter(c),
            Item::Number => is_number(c),
        }
    }
}

impl Class {
    fn has(&self, c: char, ci: bool) -> bool {
        self.items.iter().any(|i| i.has(c, ci)) != self.negate
    }
}

// ---- parsing ----

struct Parser<'a> {
    p: &'a [char],
    i: usize,
    groups: usize,
    ci: bool,
}

impl Parser<'_> {
    fn peek(&self) -> Option<char> {
        self.p.get(self.i).copied()
    }

    fn eat(&mut self, c: char) -> bool {
        if self.peek() == Some(c) {
            self.i += 1;
            true
        } else {
            false
        }
    }

    fn starts(&self, s: &str) -> bool {
        s.chars().enumerate().all(|(k, c)| self.p.get(self.i + k) == Some(&c))
    }

    fn alt(&mut self) -> Node {
        let mut alts = vec![self.cat()];
        while self.eat('|') {
            alts.push(self.cat());
        }
        if alts.len() == 1 {
            alts.pop().unwrap_or(Node::Empty)
        } else {
            Node::Alt(alts)
        }
    }

    fn cat(&mut self) -> Node {
        let mut v = Vec::new();
        while let Some(c) = self.peek() {
            if c == '|' || c == ')' {
                break;
            }
            let atom = self.atom();
            v.push(self.quantified(atom));
        }
        if v.len() == 1 {
            v.pop().unwrap_or(Node::Empty)
        } else {
            Node::Cat(v)
        }
    }

    fn number(&mut self) -> Option<u32> {
        let start = self.i;
        while self.peek().is_some_and(|c| c.is_ascii_digit()) {
            self.i += 1;
        }
        if self.i == start {
            None
        } else {
            self.p[start..self.i].iter().collect::<String>().parse().ok()
        }
    }

    fn quantified(&mut self, atom: Node) -> Node {
        let (min, max) = match self.peek() {
            Some('*') => (0, INF),
            Some('+') => (1, INF),
            Some('?') => (0, 1),
            Some('{') => {
                let save = self.i;
                self.i += 1;
                let Some(min) = self.number() else {
                    self.i = save;
                    return atom;
                };
                let max = if self.eat(',') {
                    self.number().unwrap_or(INF)
                } else {
                    min
                };
                assert!(self.eat('}'), "bad quantifier in pattern");
                self.i -= 1;
                (min, max)
            }
            _ => return atom,
        };
        self.i += 1;
        let greedy = !self.eat('?');
        assert!(self.peek() != Some('+'), "possessive quantifiers are not supported");
        Node::Repeat {
            node: Box::new(atom),
            min,
            max,
            greedy,
        }
    }

    fn atom(&mut self) -> Node {
        let c = self.p[self.i];
        self.i += 1;
        match c {
            '(' => {
                if self.starts("?i)") {
                    self.i += 3;
                    self.ci = true;
                    return Node::Empty;
                }
                let (look, behind, negate, capture) = if self.starts("?:") {
                    self.i += 2;
                    (false, false, false, false)
                } else if self.starts("?=") {
                    self.i += 2;
                    (true, false, false, false)
                } else if self.starts("?!") {
                    self.i += 2;
                    (true, false, true, false)
                } else if self.starts("?<=") {
                    self.i += 3;
                    (true, true, false, false)
                } else if self.starts("?<!") {
                    self.i += 3;
                    (true, true, true, false)
                } else {
                    assert!(self.peek() != Some('?'), "unsupported group in pattern");
                    (false, false, false, true)
                };
                let index = if capture {
                    self.groups += 1;
                    Some(self.groups)
                } else {
                    None
                };
                let inner = self.alt();
                assert!(self.eat(')'), "unclosed group in pattern");
                if look {
                    let max_len = if behind {
                        max_len(&inner).expect("lookbehind must be bounded")
                    } else {
                        0
                    };
                    Node::Look {
                        node: Box::new(inner),
                        behind,
                        negate,
                        max_len,
                    }
                } else {
                    Node::Group(Box::new(inner), index)
                }
            }
            '[' => Node::Class(Box::new(self.class())),
            '.' => Node::Any,
            '^' => Node::Start,
            '$' => Node::End,
            '\\' => self.escape(),
            c => Node::Char(c),
        }
    }

    /// After a backslash outside a class.
    fn escape(&mut self) -> Node {
        let c = self.p[self.i];
        self.i += 1;
        match c {
            'b' => Node::WordBoundary(true),
            'B' => Node::WordBoundary(false),
            _ => match self.class_escape(c) {
                Some(item) => Node::Class(Box::new(Class {
                    negate: false,
                    items: vec![item],
                })),
                None => Node::Char(literal_escape(c)),
            },
        }
    }

    /// `\s` and the like as a class item; `None` for a literal.
    fn class_escape(&mut self, c: char) -> Option<Item> {
        Some(match c {
            's' => Item::Space(true),
            'S' => Item::Space(false),
            'd' => Item::Digit(true),
            'D' => Item::Digit(false),
            'w' => Item::Word(true),
            'W' => Item::Word(false),
            'p' => {
                let item = if self.starts("{L}") {
                    Item::Letter
                } else if self.starts("{N}") {
                    Item::Number
                } else {
                    panic!("unsupported \\p class in pattern")
                };
                self.i += 3;
                item
            }
            _ => return None,
        })
    }

    fn class(&mut self) -> Class {
        let negate = self.eat('^');
        let mut items = Vec::new();
        let mut first = true;
        loop {
            let c = self.p[self.i];
            self.i += 1;
            if c == ']' && !first {
                break;
            }
            first = false;
            let lo = if c == '\\' {
                let e = self.p[self.i];
                self.i += 1;
                match self.class_escape(e) {
                    Some(item) => {
                        items.push(item);
                        continue;
                    }
                    None => literal_escape(e),
                }
            } else {
                c
            };
            if self.peek() == Some('-') && self.p.get(self.i + 1).is_some_and(|&n| n != ']') {
                self.i += 1;
                let mut hi = self.p[self.i];
                self.i += 1;
                if hi == '\\' {
                    hi = literal_escape(self.p[self.i]);
                    self.i += 1;
                }
                items.push(Item::Range(lo, hi));
            } else {
                items.push(Item::Range(lo, lo));
            }
        }
        Class { negate, items }
    }
}

fn literal_escape(c: char) -> char {
    match c {
        'n' => '\n',
        't' => '\t',
        'r' => '\r',
        'f' => '\u{c}',
        c if c.is_ascii_alphanumeric() => panic!("unsupported escape \\{c} in pattern"),
        c => c,
    }
}

/// The longest text a node can match, `None` when unbounded (Java needs a bound for lookbehind).
fn max_len(n: &Node) -> Option<usize> {
    Some(match n {
        Node::Empty | Node::Start | Node::End | Node::WordBoundary(_) | Node::Look { .. } => 0,
        Node::Char(_) | Node::Any | Node::Class(_) => 1,
        Node::Group(n, _) => max_len(n)?,
        Node::Alt(v) => v
            .iter()
            .map(max_len)
            .collect::<Option<Vec<_>>>()?
            .into_iter()
            .max()
            .unwrap_or(0),
        Node::Cat(v) => v.iter().map(max_len).collect::<Option<Vec<_>>>()?.into_iter().sum(),
        Node::Repeat { node, max, .. } => {
            if *max == INF {
                return None;
            }
            max_len(node)? * *max as usize
        }
    })
}

/// Escapes `s` so it matches literally inside a pattern (Kotlin's `Regex.escape`, which writes `\Q…\E`).
pub fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        if c.is_ascii() && !c.is_ascii_alphanumeric() && c != ' ' {
            out.push('\\');
        }
        out.push(c);
    }
    out
}

impl Regex {
    /// Compiles a fixed pattern; panics on syntax this matcher does not have (every pattern is a constant in the code).
    pub fn new(pattern: &str) -> Regex {
        Regex::build(pattern, false)
    }

    /// With `RegexOption.IGNORE_CASE` (ASCII case folding only).
    pub fn ci(pattern: &str) -> Regex {
        Regex::build(pattern, true)
    }

    fn build(pattern: &str, ci: bool) -> Regex {
        let chars: Vec<char> = pattern.chars().collect();
        let mut p = Parser {
            p: &chars,
            i: 0,
            groups: 0,
            ci,
        };
        let root = p.alt();
        assert!(p.i == chars.len(), "unbalanced ) in pattern {pattern}");
        Regex {
            root,
            groups: p.groups,
            ci: p.ci,
        }
    }

    /// `containsMatchIn` / `Matcher.find()`.
    pub fn is_match(&self, s: &str) -> bool {
        self.find(s).is_some()
    }

    /// `find`: the leftmost match, Java's alternative order.
    pub fn find(&self, s: &str) -> Option<Match> {
        let chars: Vec<char> = s.chars().collect();
        self.find_at(&chars, 0)
    }

    /// `matches` / `matchEntire`: the whole input.
    pub fn matches(&self, s: &str) -> bool {
        self.match_entire(s).is_some()
    }

    pub fn match_entire(&self, s: &str) -> Option<Match> {
        let chars: Vec<char> = s.chars().collect();
        let m = Matcher::new(self, &chars);
        let len = chars.len();
        if m.m(&self.root, 0, &mut |j| j == len) {
            Some(m.result(0, len))
        } else {
            None
        }
    }

    fn find_at(&self, chars: &[char], from: usize) -> Option<Match> {
        let m = Matcher::new(self, chars);
        for start in from..=chars.len() {
            let mut end = 0;
            if m.m(&self.root, start, &mut |j| {
                end = j;
                true
            }) {
                return Some(m.result(start, end));
            }
            m.clear();
        }
        None
    }

    /// `replace(regex, literal)`: every match replaced by `with` (used only with replacements that hold no `$` or `\`).
    pub fn replace_all(&self, s: &str, with: &str) -> String {
        let chars: Vec<char> = s.chars().collect();
        let mut out = String::with_capacity(s.len());
        let mut copied = 0;
        let mut from = 0;
        while from <= chars.len() {
            let Some(m) = self.find_at(&chars, from) else { break };
            out.extend(&chars[copied..m.start]);
            out.push_str(with);
            copied = m.end;
            from = if m.end == m.start { m.end + 1 } else { m.end };
        }
        if copied < chars.len() {
            out.extend(&chars[copied..]);
        }
        out
    }
}

struct Matcher<'a> {
    s: &'a [char],
    ci: bool,
    caps: RefCell<Vec<Option<(usize, usize)>>>,
}

impl<'a> Matcher<'a> {
    fn new(r: &Regex, s: &'a [char]) -> Matcher<'a> {
        Matcher {
            s,
            ci: r.ci,
            caps: RefCell::new(vec![None; r.groups + 1]),
        }
    }

    fn clear(&self) {
        self.caps.borrow_mut().iter_mut().for_each(|c| *c = None);
    }

    fn result(&self, start: usize, end: usize) -> Match {
        let caps = self.caps.borrow();
        let mut groups = vec![Some(self.s[start..end].iter().collect())];
        groups.extend(
            caps.iter()
                .skip(1)
                .map(|c| c.map(|(a, b)| self.s[a..b].iter().collect())),
        );
        Match { start, end, groups }
    }

    fn eq(&self, a: char, b: char) -> bool {
        a == b || (self.ci && a.is_ascii() && b.is_ascii() && a.eq_ignore_ascii_case(&b))
    }

    /// JDK 17's `\b`: `isLetterOrDigit` or `_`, and a mark after such a character.
    fn word_at(&self, i: usize) -> bool {
        let c = self.s[i];
        if c == '_' || is_letter_or_digit(c) {
            return true;
        }
        if is_mark(c) {
            let mut k = i;
            while k > 0 {
                k -= 1;
                let b = self.s[k];
                if !is_mark(b) {
                    return b == '_' || is_letter_or_digit(b);
                }
            }
        }
        false
    }

    fn one(&self, n: &Node, c: char) -> bool {
        match n {
            Node::Char(x) => self.eq(*x, c),
            Node::Any => !is_line_terminator(c),
            Node::Class(cl) => cl.has(c, self.ci),
            _ => false,
        }
    }

    /// Matches `n` at `i`, then asks `k` to go on from where it ended; the first `true` wins (Java's order).
    fn m(&self, n: &Node, i: usize, k: &mut dyn FnMut(usize) -> bool) -> bool {
        let len = self.s.len();
        match n {
            Node::Empty => k(i),
            Node::Char(_) | Node::Any | Node::Class(_) => i < len && self.one(n, self.s[i]) && k(i + 1),
            Node::Start => i == 0 && k(i),
            Node::End => {
                let at_end = i == len
                    || (i + 1 == len && is_line_terminator(self.s[i]))
                    || (i + 2 == len && self.s[i] == '\r' && self.s[i + 1] == '\n');
                at_end && k(i)
            }
            Node::WordBoundary(yes) => {
                let left = i > 0 && self.word_at(i - 1);
                let right = i < len && self.word_at(i);
                ((left != right) == *yes) && k(i)
            }
            Node::Group(inner, None) => self.m(inner, i, k),
            Node::Group(inner, Some(g)) => {
                let g = *g;
                self.m(inner, i, &mut |j| {
                    let prev = self.caps.borrow()[g];
                    self.caps.borrow_mut()[g] = Some((i, j));
                    if k(j) {
                        true
                    } else {
                        self.caps.borrow_mut()[g] = prev;
                        false
                    }
                })
            }
            Node::Alt(alts) => alts.iter().any(|a| self.m(a, i, k)),
            Node::Cat(v) => self.cat(v, i, k),
            Node::Repeat { node, min, max, greedy } => self.rep(node, *min, *max, *greedy, 0, i, k),
            Node::Look {
                node,
                behind,
                negate,
                max_len,
            } => {
                let saved = self.caps.borrow().clone();
                let found = if *behind {
                    (i.saturating_sub(*max_len)..=i)
                        .rev()
                        .any(|s| self.m(node, s, &mut |j| j == i))
                } else {
                    self.m(node, i, &mut |_| true)
                };
                if found == *negate {
                    *self.caps.borrow_mut() = saved;
                    return false;
                }
                if *negate {
                    *self.caps.borrow_mut() = saved;
                }
                k(i)
            }
        }
    }

    fn cat(&self, v: &[Node], i: usize, k: &mut dyn FnMut(usize) -> bool) -> bool {
        match v.split_first() {
            None => k(i),
            Some((first, rest)) => self.m(first, i, &mut |j| self.cat(rest, j, k)),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn rep(
        &self,
        n: &Node,
        min: u32,
        max: u32,
        greedy: bool,
        count: u32,
        i: usize,
        k: &mut dyn FnMut(usize) -> bool,
    ) -> bool {
        // A single-character node repeats without recursion per step (the common case: `\s+`, `[^)]*`, `.+?`).
        if matches!(n, Node::Char(_) | Node::Any | Node::Class(_)) {
            let mut n_max = i;
            let limit = if max == INF { usize::MAX } else { max as usize };
            while n_max < self.s.len() && n_max - i < limit && self.one(n, self.s[n_max]) {
                n_max += 1;
            }
            let lo = i + min as usize;
            if n_max < lo {
                return false;
            }
            return if greedy {
                (lo..=n_max).rev().any(k)
            } else {
                (lo..=n_max).any(k)
            };
        }
        let more = |k: &mut dyn FnMut(usize) -> bool| {
            count < max
                && self.m(n, i, &mut |j| {
                    if j == i && count >= min {
                        return false;
                    }
                    self.rep(n, min, max, greedy, count + 1, j, k)
                })
        };
        if greedy {
            if more(k) {
                return true;
            }
            count >= min && k(i)
        } else {
            if count >= min && k(i) {
                return true;
            }
            more(k)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn java_meanings() {
        assert!(Regex::new(r"\bstory\b").is_match("the story."));
        assert!(!Regex::new(r"\bstory\b").is_match("thestory"));
        // JDK 17: an accented letter is a word character for \b
        assert!(!Regex::new(r"\bfe\b").is_match("café"));
        assert!(Regex::new(r"(?<!\bat the\s)\bend of the game\b").is_match("reach the end of the game"));
        assert!(!Regex::new(r"(?<!\bat the\s)\bend of the game\b").is_match("scroll at the end of the game"));
        let m = Regex::new(r"\b(chapter|act)\s+(\d{1,3}|[ivxl]{1,5})\b")
            .find("finish act iv now")
            .unwrap();
        assert_eq!((m.group(1), m.group(2)), ("act", "iv"));
        // lazy quantifiers take the shortest
        let m = Regex::ci(r#"^(?:complete|finish) (?:the )?(.+?) campaign(?: \(.*\))?[.!]?$"#)
            .match_entire("Complete the Arrival campaign")
            .unwrap();
        assert_eq!(m.group(1), "Arrival");
        // $ before a final line terminator, but not for matches()
        assert!(Regex::new(r"done$").is_match("done\n"));
        assert!(!Regex::new(r"done").matches("done\n"));
        // \s is ASCII only; IGNORE_CASE folds ASCII only
        assert!(!Regex::new(r"a\sb").is_match("a\u{a0}b"));
        assert!(Regex::ci("abc").is_match("ABC"));
        assert!(!Regex::ci("é").is_match("É"));
        // classes with \p{L}\p{N}, ranges and a literal dash
        assert_eq!(
            Regex::new(r"[^\p{L}\p{N}]+").replace_all("Mass-Effect 2: Arrival!", " "),
            "Mass Effect 2 Arrival "
        );
        assert!(Regex::new(r"[a-z'™-]+").matches("it's-a™"));
        assert!(Regex::new(r"^\s*[:\-–—]\s*").is_match(" – x"));
        // negative lookahead and a bounded repetition of a group
        let fill = r"(?:(?!kill|destroy)[a-z'™-]+\s+){0,4}?";
        let r = Regex::new(&format!(r"\b(complete)\s+{fill}(story|campaign)\b"));
        assert!(r.is_match("complete the main campaign"));
        assert!(!r.is_match("complete kill fifty campaign"));
        // empty matches in replace
        assert_eq!(Regex::new("x*").replace_all("ab", "-"), "-a-b-");
        assert_eq!(escape("a.b (c)"), r"a\.b \(c\)");
        assert!(Regex::new(&format!("^{}$", escape("some saga ii"))).is_match("some saga ii"));
    }
}
