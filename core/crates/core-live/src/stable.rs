use crate::text::{common_prefix, is_latin};

const SENTENCE_END: &[char] = &['。', '！', '？', '.', '!', '?', '；', ';'];

/// The locked ("stable") start of an incremental translation, by local agreement: what two
/// consecutive translations agree on is locked and never changes again; the next translation is
/// forced to start with it (assistant prefix) so only the tail is computed.
///
/// Nothing after an ellipsis is locked (models write "……" for the unknown end of a half
/// sentence), nor sentence-final punctuation (the speaker is still talking), nor half a Latin word.
#[derive(Debug, Default, Clone)]
pub struct StablePrefix {
    stable: String,
    previous: Option<String>,
}

impl StablePrefix {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn stable(&self) -> &str {
        &self.stable
    }

    /// Takes the latest full translation (stable prefix + newly computed tail) and returns the
    /// updated stable prefix.
    pub fn update(&mut self, display: &str) -> &str {
        let Some(prev) = self.previous.replace(display.to_owned()) else {
            return &self.stable;
        };
        let mut agreed = common_prefix(&prev, display);
        // Don't lock half a Latin word ("see" / "sell" share "se"): back off to the word start.
        if let Some(last) = agreed.chars().last() {
            let next_prev = prev[agreed.len()..].chars().next().unwrap_or(' ');
            let next_new = display[agreed.len()..].chars().next().unwrap_or(' ');
            if is_latin(last) && (is_latin(next_prev) || is_latin(next_new)) {
                agreed = agreed.trim_end_matches(is_latin);
            }
        }
        if let Some(dots) = agreed.find(['…', '⋯']) {
            agreed = &agreed[..dots];
        }
        let agreed =
            agreed.trim_end_matches(|c: char| SENTENCE_END.contains(&c) || c.is_whitespace());
        if agreed.len() > self.stable.len() && agreed.starts_with(self.stable.as_str()) {
            self.stable = agreed.to_owned();
        }
        &self.stable
    }

    pub fn reset(&mut self) {
        self.stable.clear();
        self.previous = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn locks_only_what_two_updates_agree_on() {
        let mut p = StablePrefix::new();
        assert_eq!(p.update("今天我想"), "");
        assert_eq!(p.update("今天我想看看"), "今天我想");
        // Nothing after an ellipsis is locked.
        assert_eq!(p.update("今天我想看看当……时会发生什么"), "今天我想看看");
        assert_eq!(
            p.update("今天我想看看当政府采取行动时会发生什么。"),
            "今天我想看看当"
        );
        // Sentence-end punctuation is not locked; the lock only grows.
        assert_eq!(
            p.update("今天我想看看当政府介入并做出决策时会发生什么。"),
            "今天我想看看当政府"
        );
        assert_eq!(p.update("今天我想看看当政府介入"), "今天我想看看当政府介入");
        p.reset();
        assert_eq!(p.stable(), "");
    }

    #[test]
    fn drops_sentence_end_and_whitespace() {
        let mut p = StablePrefix::new();
        p.update("有人能给我举个例子吗？");
        assert_eq!(p.update("有人能给我举个例子吗？"), "有人能给我举个例子吗");
        let mut q = StablePrefix::new();
        q.update("Hello world. ");
        assert_eq!(q.update("Hello world. And"), "Hello world");
    }

    #[test]
    fn latin_never_locks_half_a_word() {
        let mut p = StablePrefix::new();
        p.update("Today I want to see");
        assert_eq!(p.update("Today I want to sell it"), "Today I want to");
        assert_eq!(
            p.update("Today I want to sell it"),
            "Today I want to sell it"
        );
    }
}
