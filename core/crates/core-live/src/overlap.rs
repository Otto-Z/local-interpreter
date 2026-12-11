//! Removes the words a sentence repeats from the one before it (`TextOverlap.kt`).
//!
//! After a long sentence is split while the speaker keeps going, the next piece is recognised with
//! the last 0.6 s of the previous one in front of it, so the words at the cut get their context.
//! The result then starts with the previous sentence's last few words (sometimes only the second
//! half of one, "hind" for "behind"); this aligns them and cuts them off.

use crate::text::is_cjk;

const MAX_TOKENS: usize = 6;

struct Tok {
    norm: String,
    /// Byte offset just past the token in the source string.
    end: usize,
}

fn tokens(s: &str) -> Vec<Tok> {
    let mut out = Vec::new();
    let mut it = s.char_indices().peekable();
    while let Some((i, c)) = it.next() {
        if is_cjk(c) {
            out.push(Tok {
                norm: c.to_string(),
                end: i + c.len_utf8(),
            });
        } else if c.is_alphanumeric() {
            let mut end = i + c.len_utf8();
            while let Some(&(j, d)) = it.peek() {
                if (d.is_alphanumeric() || d == '\'') && !is_cjk(d) {
                    end = j + d.len_utf8();
                    it.next();
                } else {
                    break;
                }
            }
            out.push(Tok {
                norm: s[i..end].to_lowercase(),
                end,
            });
        }
    }
    out
}

fn similar(a: &str, b: &str) -> bool {
    a == b
        || (a.chars().count().min(b.chars().count()) >= 3
            && (a.starts_with(b) || b.starts_with(a) || a.ends_with(b) || b.ends_with(a)))
}

/// Aligns the start of `cur` with the end of `prev` (at most 6 words or CJK characters; longer
/// matches may miss a third of them, the last word must match) and drops the overlap. Returns the
/// kept text, first letter capitalised, and how many words were dropped.
pub fn strip_overlap(prev: &str, cur: &str) -> (String, usize) {
    let p = tokens(prev);
    let p = &p[p.len().saturating_sub(MAX_TOKENS)..];
    let q = tokens(cur);
    let (Some(p_last), false) = (p.last(), q.is_empty()) else {
        return (cur.to_owned(), 0);
    };
    for k in (1..=p.len().min(q.len()).min(MAX_TOKENS)).rev() {
        let miss = (0..k)
            .filter(|&i| !similar(&p[p.len() - k + i].norm, &q[i].norm))
            .count();
        // With two words the earlier one is often misheard ("notice is" → "The is"): an exact
        // match of the last word lets the other one miss.
        let allowed = if k == 2 && p_last.norm == q[1].norm && q[1].norm.chars().count() >= 2 {
            1
        } else {
            k / 3
        };
        if miss <= allowed && similar(&p_last.norm, &q[k - 1].norm) {
            let rest = cur[q[k - 1].end..].trim_start_matches(|c: char| {
                c.is_whitespace() || ",.，。、;；:：!！?？".contains(c)
            });
            let mut chars = rest.chars();
            let kept = match chars.next() {
                Some(c) if c.is_lowercase() => c.to_uppercase().chain(chars).collect(),
                _ => rest.to_owned(),
            };
            return (kept, k);
        }
    }
    (cur.to_owned(), 0)
}

#[cfg(test)]
mod tests {
    use super::strip_overlap;

    fn s(prev: &str, cur: &str) -> (String, usize) {
        strip_overlap(prev, cur)
    }

    #[test]
    fn strips_repeated_english_words() {
        assert_eq!(
            s(
                "Even when the intention behind them is.",
                "Behind them is good."
            ),
            ("Good.".into(), 3)
        );
        assert_eq!(
            s("That would have made both.", "made both sides better off."),
            ("Sides better off.".into(), 2)
        );
    }

    #[test]
    fn matches_half_words_at_the_cut() {
        assert_eq!(
            s("the intention behind them is.", "hind them is good."),
            ("Good.".into(), 3)
        );
        assert_eq!(
            s(
                "And the key thing is that when there.",
                "the ceiling is below."
            ),
            ("Ceiling is below.".into(), 1)
        );
        assert_eq!(
            s(
                "And the key thing to notice is.",
                "The is that when the ceiling."
            ),
            ("That when the ceiling.".into(), 2)
        );
    }

    #[test]
    fn keeps_text_without_overlap() {
        assert_eq!(
            s(
                "this little triangle between them.",
                "Supply curve and the demand curve."
            ),
            ("Supply curve and the demand curve.".into(), 0)
        );
        assert_eq!(s("", "Anything."), ("Anything.".into(), 0));
        // One short word that happens to match is not an overlap (is ≠ this).
        assert_eq!(
            s("the price of this.", "is not allowed."),
            ("is not allowed.".into(), 0)
        );
    }

    #[test]
    fn strips_repeated_chinese_characters() {
        assert_eq!(
            s("我们今天讲市场均衡。", "市场均衡和价格上限"),
            ("和价格上限".into(), 4)
        );
        assert_eq!(s("价格上限。", "我们来看"), ("我们来看".into(), 0));
    }

    #[test]
    fn whole_piece_can_be_overlap() {
        assert_eq!(s("the intention is good.", "is good."), (String::new(), 2));
    }
}
