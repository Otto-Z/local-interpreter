//! Cuts long sentences where the speaker barely pauses (`maybeSplitLong` and `fluidCutSoon` in
//! the app's LiveController.kt, same thresholds).
//!
//! When someone talks without a 400 ms pause, or there is steady background sound, the Silero VAD
//! keeps the sentence open; its own `max_speech` doesn't force a cut on continuous speech either
//! (the tablet once produced a 28 s sentence). So, from the level of every 32 ms window:
//!
//! * after 5 s, a pause of 6 windows (192 ms) cuts; after 6.5 s, 4 windows (128 ms) do;
//! * after 8 s without one, the cut goes into the longest quiet run of the last second (ties: the
//!   quieter one), or at its quietest point when there is none, so a sentence ends at most about
//!   a second after the 8 s mark.
//!
//! "Quiet" is below 35% of the median level of the last 2 s of this sentence, or close to the
//! noise floor (with background music a pause only drops to about the floor). The cut lands at
//! the quietest 3-window spot of the pause, not its middle: pauses often run into the next word's
//! soft fricative, and a cut in the middle turned "both sides" into "both si|des".
//!
//! Nothing here touches audio or a clock; the session feeds one level per window.

/// Samples per level window (the Silero VAD window).
pub const WINDOW: u64 = 512;
const RATE: u64 = 16_000;
/// Window levels kept (20 s).
const LEVEL_HISTORY: usize = 640;
/// A sentence starts this much before the VAD reports speech (it needs ~0.3 s of voice first).
const PRE_ROLL: u64 = RATE / 2;
/// Sentence length after which a pause of [`PAUSE_MIN_WINDOWS`] cuts.
pub const SPLIT_SOFT: u64 = RATE * 5;
/// Sentence length after which [`PAUSE_RELAXED_WINDOWS`] are enough.
pub const SPLIT_RELAX: u64 = RATE * 13 / 2;
/// Sentence length after which the sentence is cut even without a pause.
pub const SPLIT_HARD: u64 = RATE * 8;
/// Closures of t/k/d inside a word last 50–150 ms, so just past 5 s the pause must be longer.
const PAUSE_MIN_WINDOWS: usize = 6;
const PAUSE_RELAXED_WINDOWS: usize = 4;
/// The forced cut looks at the last second.
const HARD_SEARCH_WINDOWS: u64 = 32;
/// Quiet windows that hold an incremental translation in a sentence shorter than 5 s.
const HOLD_QUIET_WINDOWS: usize = 5;
/// The piece before a cut is at least 1 s, so no half-word fragments.
const MIN_PIECE: u64 = RATE;
/// Window levels of the median "speaking" level (2 s).
const MEDIAN_WINDOWS: u64 = 62;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SplitReason {
    /// A short pause in a sentence longer than 5 s.
    Pause,
    /// No pause after 8 s.
    Forced,
}

/// A cut of the sentence still being spoken.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Split {
    /// Where the piece starts (the sentence start or the previous cut).
    pub start: u64,
    /// Where it ends; speech goes on from here.
    pub cut: u64,
    pub reason: SplitReason,
    /// Length of the pause cut into (0 for a forced cut without one).
    pub pause_ms: u64,
}

/// Why an incremental translation should wait: a cut is coming that would discard it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CutSoon {
    /// The sentence will pass the forced-cut length before the translation is done.
    ForcedCut,
    /// The level has been low for a few windows: a VAD cut or a split is about to happen.
    Pause,
}

#[derive(Debug, Clone)]
pub struct Splitter {
    levels: Vec<f32>,
    windows: u64,
    noise_floor: f32,
    utt_start: Option<u64>,
    was_speech: bool,
    committed: u64,
}

impl Default for Splitter {
    fn default() -> Self {
        Self::new(None)
    }
}

impl Splitter {
    /// `noise_floor`: a measured room level (the app's 2 s calibration) to start from.
    pub fn new(noise_floor: Option<f32>) -> Self {
        Self {
            levels: vec![0.0; LEVEL_HISTORY],
            windows: 0,
            noise_floor: noise_floor
                .filter(|f| (0.0005..=0.03).contains(f))
                .unwrap_or(0.002),
            utt_start: None,
            was_speech: false,
            committed: 0,
        }
    }

    /// Samples seen.
    pub fn fed(&self) -> u64 {
        self.windows * WINDOW
    }

    /// Adaptive estimate of the background level (RMS).
    pub fn noise_floor(&self) -> f32 {
        self.noise_floor
    }

    /// End of the audio already sent to final recognition.
    pub fn committed(&self) -> u64 {
        self.committed
    }

    /// Marks audio up to `upto` as sent to final recognition.
    pub fn commit(&mut self, upto: u64) {
        self.committed = self.committed.max(upto);
    }

    /// Records the next window: its RMS level and whether the VAD calls it speech.
    pub fn on_window(&mut self, level: f32, is_speech: bool) {
        self.levels[(self.windows % LEVEL_HISTORY as u64) as usize] = level;
        self.windows += 1;
        if is_speech && !self.was_speech {
            self.utt_start = Some(self.fed().saturating_sub(PRE_ROLL).max(self.committed));
        } else if !is_speech {
            self.utt_start = None;
        }
        self.was_speech = is_speech;
        // Track the floor only between utterances: quickly down to a quieter room, slowly up
        // to a steady fan or air conditioner.
        if !is_speech && level > 0.0002 {
            let f = self.noise_floor;
            self.noise_floor = if level < f {
                f * 0.88 + level * 0.12
            } else if level < f * 3.0 {
                f * 0.97 + level * 0.03
            } else {
                f
            }
            .clamp(0.0012, 0.03);
        }
    }

    fn level(&self, window: i64) -> f32 {
        if window < 0 || window >= self.windows as i64 {
            0.0
        } else {
            self.levels[(window as u64 % LEVEL_HISTORY as u64) as usize]
        }
    }

    /// Start of the unsent part of the current sentence and the last window, if speaking.
    fn piece(&self) -> Option<(u64, i64, i64)> {
        let utt = self.utt_start?;
        let start = utt.max(self.committed);
        let last = self.windows as i64 - 1;
        let first = (start / WINDOW) as i64 + 1;
        Some((start, last, first))
    }

    /// Quiet line: 35% of the median level of the last 2 s (not before `first`), or near the floor.
    fn quiet_line(&self, last: i64, first: i64) -> f32 {
        let from = (last - MEDIAN_WINDOWS as i64).max(first);
        let mut recent: Vec<f32> = (from..=last).map(|w| self.level(w)).collect();
        if recent.is_empty() {
            return self.noise_floor * 1.3;
        }
        recent.sort_by(f32::total_cmp);
        (recent[recent.len() / 2] * 0.35).max(self.noise_floor * 1.3)
    }

    fn quiet_run(&self, last: i64, first: i64, quiet: f32, max: usize) -> usize {
        let mut run = 0;
        while run < max && last - run as i64 >= first && self.level(last - run as i64) < quiet {
            run += 1;
        }
        run
    }

    /// Middle of the window in `[from, to]` whose 3-window average level is lowest.
    fn quietest_cut(&self, from: i64, to: i64, last: i64) -> u64 {
        let mut best = to;
        let mut best_avg = f32::MAX;
        for w in from..=to {
            let next = if w < last {
                self.level(w + 1)
            } else {
                self.level(w)
            };
            let avg = (self.level(w - 1) + self.level(w) + next) / 3.0;
            if avg < best_avg {
                best_avg = avg;
                best = w;
            }
        }
        best.max(0) as u64 * WINDOW + WINDOW / 2
    }

    /// Whether the sentence being spoken should be cut now. The caller sends `start..cut` to
    /// final recognition and calls [`commit`](Self::commit)`(cut)`.
    pub fn split(&self, is_speech: bool) -> Option<Split> {
        if !is_speech {
            return None;
        }
        let (start, last, first) = self.piece()?;
        let len = self.fed().saturating_sub(start);
        if len < SPLIT_SOFT {
            return None;
        }
        let quiet = self.quiet_line(last, first);
        let run = self.quiet_run(last, first, quiet, 40);
        let need = if len >= SPLIT_RELAX {
            PAUSE_RELAXED_WINDOWS
        } else {
            PAUSE_MIN_WINDOWS
        };
        let (cut, reason, pause_windows) = if run >= need {
            let cut = self.quietest_cut(last - run as i64 + 1, last, last);
            (cut, SplitReason::Pause, run)
        } else if len >= SPLIT_HARD {
            // Longest quiet run in the last second (leaving the piece at least 1 s).
            let from = (last - HARD_SEARCH_WINDOWS as i64 + 1).max(first + 31);
            let (mut best_start, mut best_run, mut best_mean) = (-1i64, 0usize, f32::MAX);
            let (mut cur_start, mut cur, mut cur_sum) = (-1i64, 0usize, 0f32);
            for w in from..=last {
                let l = self.level(w);
                if l < quiet {
                    if cur == 0 {
                        cur_start = w;
                        cur_sum = 0.0;
                    }
                    cur += 1;
                    cur_sum += l;
                    let mean = cur_sum / cur as f32;
                    if cur > best_run || (cur == best_run && mean < best_mean) {
                        best_run = cur;
                        best_start = cur_start;
                        best_mean = mean;
                    }
                } else {
                    cur = 0;
                }
            }
            if best_run >= 2 {
                let cut = self.quietest_cut(best_start, best_start + best_run as i64 - 1, last);
                (cut, SplitReason::Forced, best_run)
            } else {
                (
                    self.quietest_cut(from + 1, last - 1, last),
                    SplitReason::Forced,
                    0,
                )
            }
        } else {
            return None;
        };
        if cut < start + MIN_PIECE {
            return None;
        }
        Some(Split {
            start,
            cut,
            reason,
            pause_ms: pause_windows as u64 * WINDOW * 1000 / RATE,
        })
    }

    /// Whether a cut is likely before an incremental translation of `expected_ms` finishes
    /// (it would be discarded). `forced` is false when long sentences are not split.
    pub fn cut_soon(&self, expected_ms: u64, forced: bool) -> Option<CutSoon> {
        let (start, last, first) = self.piece()?;
        let len = self.fed().saturating_sub(start);
        if forced && len + expected_ms * RATE / 1000 >= SPLIT_HARD {
            return Some(CutSoon::ForcedCut);
        }
        if last - first < 15 {
            return None;
        }
        let quiet = self.quiet_line(last, first);
        let run = self.quiet_run(last, first, quiet, 20);
        let need = if len >= SPLIT_RELAX {
            PAUSE_RELAXED_WINDOWS - 1
        } else if len >= SPLIT_SOFT {
            PAUSE_MIN_WINDOWS - 2
        } else {
            HOLD_QUIET_WINDOWS
        };
        (run >= need.max(2)).then_some(CutSoon::Pause)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const LOUD: f32 = 0.05;
    const SOFT: f32 = 0.004;

    fn windows(seconds: f64) -> usize {
        (seconds * RATE as f64 / WINDOW as f64).round() as usize
    }

    fn feed(s: &mut Splitter, n: usize, level: f32, speech: bool) -> Option<Split> {
        for _ in 0..n {
            s.on_window(level, speech);
            if let Some(hit) = s.split(speech) {
                return Some(hit);
            }
        }
        None
    }

    #[test]
    fn short_pauses_in_short_sentences_do_not_cut() {
        let mut s = Splitter::new(None);
        assert_eq!(feed(&mut s, windows(3.0), LOUD, true), None);
        // 192 ms dip at 3 s: too early for a split, the VAD decides.
        assert_eq!(feed(&mut s, 6, SOFT, true), None);
        assert_eq!(feed(&mut s, windows(1.5), LOUD, true), None);
    }

    #[test]
    fn a_pause_after_five_seconds_cuts_inside_it() {
        let mut s = Splitter::new(None);
        assert_eq!(feed(&mut s, windows(5.2), LOUD, true), None);
        let before = s.fed();
        let split = feed(&mut s, 6, SOFT, true).expect("cut at the pause");
        assert_eq!(split.reason, SplitReason::Pause);
        assert_eq!(split.start, 0);
        assert!(
            split.cut > before && split.cut < s.fed(),
            "{split:?} not in the pause"
        );
        assert_eq!(split.pause_ms, 192);
        // 4 windows are not enough before 6.5 s.
        let mut t = Splitter::new(None);
        feed(&mut t, windows(5.5), LOUD, true);
        assert_eq!(feed(&mut t, 4, SOFT, true), None);
    }

    #[test]
    fn after_six_and_a_half_seconds_a_shorter_pause_is_enough() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(6.7), LOUD, true);
        let split = feed(&mut s, 4, SOFT, true).expect("cut");
        assert_eq!(split.reason, SplitReason::Pause);
        assert_eq!(split.pause_ms, 128);
    }

    #[test]
    fn eight_seconds_without_a_pause_forces_a_cut_at_the_quietest_spot() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(7.5), LOUD, true);
        // A 64 ms dip (too short for a pause cut) inside the last second.
        let dip = s.fed();
        assert_eq!(feed(&mut s, 2, LOUD * 0.2, true), None);
        let split = feed(&mut s, windows(1.0), LOUD, true).expect("forced cut");
        assert_eq!(split.reason, SplitReason::Forced);
        assert!(s.fed() <= SPLIT_HARD + WINDOW, "cut late: {}", s.fed());
        assert_eq!(split.cut, dip + WINDOW / 2);
        assert_eq!(split.pause_ms, 64);
        // Without any dip it still cuts at 8 s.
        let mut t = Splitter::new(None);
        let split = feed(&mut t, windows(9.0), LOUD, true).expect("forced cut");
        assert_eq!(split.reason, SplitReason::Forced);
        assert!(t.fed() <= SPLIT_HARD + WINDOW);
        assert!(
            split.cut >= SPLIT_HARD - RATE && split.cut < t.fed(),
            "{split:?}"
        );
    }

    #[test]
    fn the_next_piece_starts_at_the_cut() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(5.2), LOUD, true);
        let first = feed(&mut s, 6, SOFT, true).unwrap();
        s.commit(first.cut);
        // Still speaking: the next piece needs another 5 s from the cut.
        assert_eq!(feed(&mut s, windows(4.0), LOUD, true), None);
        let second = feed(&mut s, windows(5.0), LOUD, true).expect("forced cut of the 2nd piece");
        assert_eq!(second.start, first.cut);
    }

    #[test]
    fn silence_resets_the_sentence() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(4.0), LOUD, true);
        feed(&mut s, windows(0.5), 0.001, false);
        assert_eq!(feed(&mut s, windows(4.0), LOUD, true), None);
    }

    #[test]
    fn noise_floor_follows_the_room_between_utterances() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(3.0), 0.005, false);
        assert!(s.noise_floor() > 0.0045, "{}", s.noise_floor());
        // A sudden sound far above the floor is not taken for the room.
        let f = s.noise_floor();
        feed(&mut s, 3, 0.05, false);
        assert_eq!(s.noise_floor(), f);
        feed(&mut s, windows(3.0), 0.0015, false);
        assert!(s.noise_floor() < 0.002, "{}", s.noise_floor());
        // Speech never moves it.
        let f = s.noise_floor();
        feed(&mut s, windows(1.0), 0.0001, true);
        assert_eq!(s.noise_floor(), f);
        assert_eq!(Splitter::new(Some(0.005)).noise_floor(), 0.005);
        assert_eq!(Splitter::new(Some(0.5)).noise_floor(), 0.002);
    }

    #[test]
    fn cut_soon_sees_pauses_and_the_forced_cut_coming() {
        let mut s = Splitter::new(None);
        feed(&mut s, windows(2.0), LOUD, true);
        assert_eq!(s.cut_soon(900, true), None);
        feed(&mut s, 5, SOFT, true);
        assert_eq!(s.cut_soon(900, true), Some(CutSoon::Pause));
        feed(&mut s, windows(4.6), LOUD, true);
        // 6.8 s spoken + 1.3 s of translation passes 8 s.
        assert_eq!(s.cut_soon(1300, true), Some(CutSoon::ForcedCut));
        assert_eq!(s.cut_soon(1300, false), None);
        assert_eq!(s.cut_soon(500, true), None);
    }
}
