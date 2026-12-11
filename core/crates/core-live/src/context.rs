/// Longest background text handed to the next segment, for alphabetic and CJK text.
pub const CONTEXT_MAX_LATIN: usize = 100;
pub const CONTEXT_MAX_CJK: usize = 50;
const MIN_TAIL: usize = 12;
const ENDS: &[char] = &['。', '！', '？', '.', '!', '?', '；', ';'];

/// Background for the segment after a forced cut: only the sentence that was still unfinished.
///
/// It has to be short: the tablet prefills about 30 characters per second, so every character of
/// background delays the next segment's first incremental translation by ~30 ms. Takes the text
/// after the last sentence end (plus the sentence before when that tail is very short), at most
/// [`CONTEXT_MAX_LATIN`] characters starting at a word boundary, or [`CONTEXT_MAX_CJK`] for CJK.
pub fn context_text(src: &str) -> String {
    let t: Vec<char> = src.trim().chars().collect();
    if t.is_empty() {
        return String::new();
    }
    let cjk = t.iter().filter(|&&c| is_cjk_script(c)).count() * 3 > t.len();
    let max = if cjk {
        CONTEXT_MAX_CJK
    } else {
        CONTEXT_MAX_LATIN
    };
    // The half sentence after the last sentence end; too short → from the sentence end before.
    // A sentence end at the very end does not count (the previous segment just finished a sentence).
    let mut body_len = t.len();
    while body_len > 0 && ENDS.contains(&t[body_len - 1]) {
        body_len -= 1;
    }
    let body = &t[..body_len];
    let mut start = sentence_start(body, body.len());
    if body.len() - start < MIN_TAIL && start > 0 {
        start = sentence_start(body, start - 1);
    }
    let mut out: Vec<char> = trim(&t[start..]).to_vec();
    if out.len() > max {
        out = out[out.len() - max..].to_vec();
        if !cjk {
            if let Some(space) = out.iter().position(|&c| c == ' ') {
                if space <= 30 {
                    out = out[space + 1..].to_vec();
                }
            }
        }
    }
    trim(&out).iter().collect()
}

/// Position after the last sentence end before `end`; 0 if there is none.
fn sentence_start(s: &[char], end: usize) -> usize {
    s[..end]
        .iter()
        .rposition(|c| ENDS.contains(c))
        .map_or(0, |i| i + 1)
}

fn trim(s: &[char]) -> &[char] {
    let start = s.iter().position(|c| !c.is_whitespace()).unwrap_or(s.len());
    let end = s
        .iter()
        .rposition(|c| !c.is_whitespace())
        .map_or(start, |i| i + 1);
    &s[start..end]
}

/// Han, Hiragana, Katakana and Hangul characters.
fn is_cjk_script(c: char) -> bool {
    matches!(c as u32,
        0x1100..=0x11FF
        | 0x2E80..=0x2FDF
        | 0x3005 | 0x3007 | 0x3021..=0x3029
        | 0x3041..=0x3096 | 0x309D..=0x309F
        | 0x30A1..=0x30FA | 0x30FD..=0x30FF
        | 0x3131..=0x318E
        | 0x3400..=0x4DBF
        | 0x4E00..=0x9FFF
        | 0xA960..=0xA97F
        | 0xAC00..=0xD7FF
        | 0xF900..=0xFAFF
        | 0xFF66..=0xFFDC
        | 0x20000..=0x3FFFF)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_only_the_unfinished_sentence() {
        assert_eq!(
            context_text(
                "So the price goes up. And when the price ceiling is below the equilibrium "
            ),
            "And when the price ceiling is below the equilibrium"
        );
        assert_eq!(
            context_text("我们先看供给。然后需求曲线向右移动的时候价格会上升但是数量"),
            "然后需求曲线向右移动的时候价格会上升但是数量"
        );
    }

    #[test]
    fn short_tail_takes_the_previous_sentence_too() {
        assert_eq!(
            context_text("Supply and demand. Today I want to look at price ceilings. A price"),
            "Today I want to look at price ceilings. A price"
        );
        // The previous segment ended exactly at a sentence end: keep the whole sentence.
        assert_eq!(context_text("We saw a shortage."), "We saw a shortage.");
        assert_eq!(context_text("   "), "");
    }

    #[test]
    fn caps_length_at_word_boundaries() {
        let words: Vec<String> = (1..=40).map(|i| format!("word{i}")).collect();
        let out = context_text(&words.join(" "));
        assert!(out.chars().count() <= CONTEXT_MAX_LATIN);
        assert!(out.starts_with("word"), "{out}");
        assert!(out.ends_with("word40"));
        let han = "价格上限".repeat(30);
        assert_eq!(context_text(&han).chars().count(), CONTEXT_MAX_CJK);
    }
}
