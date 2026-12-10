use crate::text::{is_clause_end, words};

/// Fewer words than this never start an incremental translation.
pub const FLUID_MIN_WORDS: usize = 2;

/// Decides when a streaming partial result is worth an incremental translation: every `step`
/// new words (see [`crate::FluidPacer`]), or earlier when the partial ends a clause. Counting
/// restarts with every sentence cut (a new `epoch`).
#[derive(Debug, Default, Clone)]
pub struct FluidTrigger {
    epoch: Option<u64>,
    triggered_words: usize,
}

impl FluidTrigger {
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns the word count of `text` if it should be translated now.
    pub fn on_partial(&mut self, epoch: u64, text: &str, step: usize) -> Option<usize> {
        if self.epoch != Some(epoch) {
            self.epoch = Some(epoch);
            self.triggered_words = 0;
        }
        let n = words(text);
        let clause_end = text.chars().last().is_some_and(is_clause_end);
        if n >= FLUID_MIN_WORDS
            && (n >= self.triggered_words + step.max(1) || (clause_end && n > self.triggered_words))
        {
            self.triggered_words = n;
            Some(n)
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn triggers_every_step_words_and_at_clause_ends() {
        let mut t = FluidTrigger::new();
        assert_eq!(t.on_partial(0, "Today", 3), None);
        assert_eq!(t.on_partial(0, "Today I", 3), None);
        assert_eq!(t.on_partial(0, "Today I want", 3), Some(3));
        assert_eq!(t.on_partial(0, "Today I want to", 3), None);
        // A clause end sends what is there right away.
        assert_eq!(t.on_partial(0, "Today I want to look,", 3), Some(5));
        assert_eq!(t.on_partial(0, "Today I want to look, at", 3), None);
        assert_eq!(
            t.on_partial(0, "Today I want to look, at price ceilings", 3),
            Some(8)
        );
        // A larger step waits longer.
        assert_eq!(
            t.on_partial(0, "Today I want to look, at price ceilings and how", 5),
            None
        );
        assert_eq!(
            t.on_partial(
                0,
                "Today I want to look, at price ceilings and how they work today",
                5
            ),
            Some(13)
        );
    }

    #[test]
    fn new_epoch_starts_counting_again() {
        let mut t = FluidTrigger::new();
        assert_eq!(t.on_partial(0, "one two three four", 3), Some(4));
        assert_eq!(t.on_partial(1, "five", 3), None);
        assert_eq!(t.on_partial(1, "five six seven", 3), Some(3));
        // Two CJK characters are one word.
        let mut c = FluidTrigger::new();
        assert_eq!(c.on_partial(0, "今天", 3), None);
        assert_eq!(c.on_partial(0, "今天我们看", 3), Some(3));
        assert_eq!(c.on_partial(0, "今天我们看，", 3), None);
        assert_eq!(c.on_partial(0, "今天我们看一下，", 3), Some(4));
    }
}
