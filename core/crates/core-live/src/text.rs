/// Word count used for queue limits and the fluid step: a run of Latin letters/digits (and `'`)
/// is one word; two CJK characters count as one word.
pub fn words(text: &str) -> usize {
    let mut latin = 0usize;
    let mut cjk = 0usize;
    let mut in_word = false;
    for c in text.chars() {
        if is_cjk(c) {
            cjk += 1;
            in_word = false;
        } else if c.is_alphanumeric() || c == '\'' {
            if !in_word {
                latin += 1;
            }
            in_word = true;
        } else {
            in_word = false;
        }
    }
    latin + cjk.div_ceil(2)
}

/// Kana, CJK ideographs (incl. extension A and compatibility) and Hangul syllables.
pub(crate) fn is_cjk(c: char) -> bool {
    matches!(c as u32,
        0x3040..=0x30FF | 0x3400..=0x9FFF | 0xAC00..=0xD7AF | 0xF900..=0xFAFF)
}

/// Letters and digits of alphabetic scripts (below the CJK radicals block), plus `'`.
pub(crate) fn is_latin(c: char) -> bool {
    (c as u32) < 0x2E80 && (c.is_alphanumeric() || c == '\'')
}

/// Longest common prefix of two strings, on character boundaries.
pub fn common_prefix<'a>(a: &'a str, b: &str) -> &'a str {
    let mut end = 0;
    for ((i, ca), cb) in a.char_indices().zip(b.chars()) {
        if ca != cb {
            break;
        }
        end = i + ca.len_utf8();
    }
    &a[..end]
}

/// Locked start + newly computed tail of an incremental translation. The lock never ends in
/// whitespace, so a space goes back in between when both sides are Latin letters or digits.
pub fn fluid_join(stable: &str, tail: &str) -> String {
    let latin = |c: Option<char>| c.is_some_and(|c| (c as u32) < 0x2E80 && c.is_alphanumeric());
    if !stable.is_empty() && latin(stable.chars().last()) && latin(tail.chars().next()) {
        format!("{stable} {tail}")
    } else {
        format!("{stable}{tail}")
    }
}

/// Sentence or clause end after which a fluid translation is worth sending early.
pub(crate) fn is_clause_end(c: char) -> bool {
    matches!(
        c,
        '，' | '。' | '！' | '？' | ',' | '.' | '!' | '?' | '；' | ';'
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn counts_words() {
        assert_eq!(words("Don't let them tell you, 2017."), 6);
        assert_eq!(words("今天天气很好"), 3);
        assert_eq!(words("用 GPU 跑"), 2);
        assert_eq!(words(" ,. "), 0);
        assert_eq!(words("今"), 1);
    }

    #[test]
    fn joins_with_a_space_only_between_latin_words() {
        assert_eq!(
            fluid_join("Hello world", "and more"),
            "Hello world and more"
        );
        assert_eq!(fluid_join("Hello world", ", and"), "Hello world, and");
        assert_eq!(fluid_join("今天我想", "看看"), "今天我想看看");
        assert_eq!(fluid_join("", "tail"), "tail");
        assert_eq!(fluid_join("stable", ""), "stable");
        assert_eq!(fluid_join("GPU", "跑"), "GPU跑");
    }

    #[test]
    fn common_prefix_respects_characters() {
        assert_eq!(common_prefix("a😀", "a😁"), "a");
        assert_eq!(common_prefix("价格上限", "价格下限"), "价格");
        assert_eq!(common_prefix("abc", "abc"), "abc");
        assert_eq!(common_prefix("", "abc"), "");
    }
}
