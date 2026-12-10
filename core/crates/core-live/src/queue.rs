use std::collections::VecDeque;
use std::sync::{Mutex, MutexGuard};

use crate::text::words;

/// Two waiting sentences up to this many words together are translated as one.
pub const MERGE_MAX_WORDS: usize = 40;
/// Quiet time before skipped sentences are translated after all, and its cap after interruptions.
pub const BACKFILL_IDLE_MS: u64 = 2_000;
pub const BACKFILL_IDLE_MAX_MS: u64 = 8_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum JobKind {
    /// A sentence just spoken.
    Live,
    /// A retranslation the user asked for (never skipped).
    Manual,
    /// A sentence skipped while translation was behind, translated when things are quiet.
    Backfill,
}

/// One job handed to the translator by [`TranslateQueue::next`].
#[derive(Debug)]
pub struct Entry<T> {
    pub job: T,
    pub kind: JobKind,
    id: u64,
}

/// What happened to a live sentence offered while another one was already waiting.
#[derive(Debug, Clone, PartialEq)]
pub enum Offer<T> {
    /// It took the waiting slot (and starts as soon as the translator is free).
    Queued,
    /// It was merged with the waiting sentence `older` into `merged` (`words` in total).
    Merged { older: T, merged: T, words: usize },
    /// The waiting sentence was moved to backfill; the new one waits instead. Together they had
    /// `combined_words` words, over the merge limit.
    Skipped { skipped: T, combined_words: usize },
}

type TextOf<T> = Box<dyn Fn(&T) -> String + Send + Sync>;
type Merge<T> = Box<dyn Fn(&T, &T) -> T + Send + Sync>;

struct State<T> {
    waiting: Option<T>,
    manual: VecDeque<T>,
    backfill: VecDeque<T>,
    in_flight: Option<(u64, JobKind)>,
    cancel_requested: bool,
    committed: bool,
    idle_ms: u64,
    next_id: u64,
}

/// Queueing policy for live translation (port of the Android `TranslateQueue.kt`).
///
/// A hot tablet needed 6–9 s per sentence while the lecturer finished one every 4–5 s; with an
/// unbounded queue the subtitles fell 115 s behind. Now:
/// * live sentences are at most "one being translated + one waiting". When another arrives, the
///   waiting one is merged with it if both are short together, otherwise it moves to backfill;
/// * backfill runs in order when the translator is idle and nobody has spoken for a while; a live
///   sentence arriving meanwhile cancels it (it goes back to the front) and doubles the quiet time
///   needed next, up to a cap; a completed backfill resets it;
/// * manual retranslations queue in order and are never skipped.
///
/// Every method locks, so the recognizer and the translator threads may call it concurrently.
pub struct TranslateQueue<T> {
    state: Mutex<State<T>>,
    text_of: TextOf<T>,
    merge: Merge<T>,
    merge_max_words: usize,
    idle_base_ms: u64,
    idle_max_ms: u64,
}

impl<T: Clone> TranslateQueue<T> {
    /// `text_of` gives a job's source text; `merge(older, newer)` joins two jobs into one.
    pub fn new(
        text_of: impl Fn(&T) -> String + Send + Sync + 'static,
        merge: impl Fn(&T, &T) -> T + Send + Sync + 'static,
    ) -> Self {
        Self::with_limits(
            text_of,
            merge,
            MERGE_MAX_WORDS,
            BACKFILL_IDLE_MS,
            BACKFILL_IDLE_MAX_MS,
        )
    }

    pub fn with_limits(
        text_of: impl Fn(&T) -> String + Send + Sync + 'static,
        merge: impl Fn(&T, &T) -> T + Send + Sync + 'static,
        merge_max_words: usize,
        idle_base_ms: u64,
        idle_max_ms: u64,
    ) -> Self {
        Self {
            state: Mutex::new(State {
                waiting: None,
                manual: VecDeque::new(),
                backfill: VecDeque::new(),
                in_flight: None,
                cancel_requested: false,
                committed: false,
                idle_ms: idle_base_ms,
                next_id: 1,
            }),
            text_of: Box::new(text_of),
            merge: Box::new(merge),
            merge_max_words,
            idle_base_ms,
            idle_max_ms: idle_max_ms.max(idle_base_ms),
        }
    }

    fn lock(&self) -> MutexGuard<'_, State<T>> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn offer_live(&self, job: T) -> Offer<T> {
        let mut s = self.lock();
        let Some(old) = s.waiting.take() else {
            s.waiting = Some(job);
            return Offer::Queued;
        };
        let total = words(&(self.text_of)(&old)) + words(&(self.text_of)(&job));
        if total <= self.merge_max_words {
            let merged = (self.merge)(&old, &job);
            s.waiting = Some(merged.clone());
            Offer::Merged {
                older: old,
                merged,
                words: total,
            }
        } else {
            s.backfill.push_back(old.clone());
            s.waiting = Some(job);
            Offer::Skipped {
                skipped: old,
                combined_words: total,
            }
        }
    }

    pub fn offer_manual(&self, job: T) {
        self.lock().manual.push_back(job);
    }

    /// The translator's next job: the waiting live sentence, then manual jobs, then backfill once
    /// it has been quiet for long enough (`quiet_ms`: time without speech or new sentences;
    /// pass `u64::MAX` after the session ended). `None` when there is nothing to do.
    pub fn next(&self, quiet_ms: u64) -> Option<Entry<T>> {
        let mut s = self.lock();
        let (job, kind) = if let Some(live) = s.waiting.take() {
            (live, JobKind::Live)
        } else if let Some(m) = s.manual.pop_front() {
            (m, JobKind::Manual)
        } else if !s.backfill.is_empty() && quiet_ms >= s.idle_ms {
            (s.backfill.pop_front()?, JobKind::Backfill)
        } else {
            return None;
        };
        let id = s.next_id;
        s.next_id += 1;
        s.in_flight = Some((id, kind));
        s.cancel_requested = false;
        s.committed = false;
        Some(Entry { job, kind, id })
    }

    /// While a backfill job runs and a live sentence is waiting: calls `cancel` (under the lock,
    /// so it cannot hit the next live job) and returns true. Each backfill job is cancelled at
    /// most once, and never after its result was committed.
    pub fn cancel_backfill_for_live(&self, cancel: impl FnOnce()) -> bool {
        let mut s = self.lock();
        let Some((_, kind)) = s.in_flight else {
            return false;
        };
        if kind != JobKind::Backfill || s.waiting.is_none() || s.cancel_requested || s.committed {
            return false;
        }
        s.cancel_requested = true;
        cancel();
        true
    }

    /// Call before writing a result: false means the backfill job was cancelled and its result
    /// must be dropped ([`finish`](Self::finish) puts it back). After true it can't be cancelled.
    pub fn try_commit(&self, entry: &Entry<T>) -> bool {
        let mut s = self.lock();
        if s.in_flight.map(|(id, _)| id) != Some(entry.id) {
            return true;
        }
        if s.cancel_requested {
            return false;
        }
        s.committed = true;
        true
    }

    /// A job is done (succeeded, failed or cancelled). Returns true if it was a cancelled backfill
    /// job, which is now back at the front of the backfill queue.
    pub fn finish(&self, entry: Entry<T>) -> bool {
        let mut s = self.lock();
        let current = s.in_flight.map(|(id, _)| id) == Some(entry.id);
        let was_cancelled = current && s.cancel_requested && !s.committed;
        if current {
            s.in_flight = None;
            s.cancel_requested = false;
            s.committed = false;
        }
        if entry.kind != JobKind::Backfill {
            return false;
        }
        if was_cancelled {
            s.backfill.push_front(entry.job);
            s.idle_ms = (s.idle_ms * 2).min(self.idle_max_ms);
            return true;
        }
        s.idle_ms = self.idle_base_ms;
        false
    }

    /// Live and manual jobs, running or waiting (backfill excluded).
    pub fn pending(&self) -> usize {
        let s = self.lock();
        s.waiting.is_some() as usize + s.manual.len() + Self::live_in_flight(&s) as usize
    }

    /// Sentences still to backfill, including one being backfilled now.
    pub fn backfill_count(&self) -> usize {
        let s = self.lock();
        s.backfill.len() + matches!(s.in_flight, Some((_, JobKind::Backfill))) as usize
    }

    /// A live or manual job is running or waiting (backfill does not count).
    pub fn live_busy(&self) -> bool {
        let s = self.lock();
        s.waiting.is_some() || !s.manual.is_empty() || Self::live_in_flight(&s)
    }

    pub fn has_waiting(&self) -> bool {
        self.lock().waiting.is_some()
    }

    pub fn in_flight_kind(&self) -> Option<JobKind> {
        self.lock().in_flight.map(|(_, k)| k)
    }

    /// Quiet time backfill needs now (grows after interruptions).
    pub fn backfill_idle_ms(&self) -> u64 {
        self.lock().idle_ms
    }

    /// Removes not-yet-started backfill jobs matching `pred` (e.g. from a previous session).
    pub fn remove_backfill(&self, mut pred: impl FnMut(&T) -> bool) -> Vec<T> {
        let mut s = self.lock();
        let (removed, kept): (Vec<T>, Vec<T>) = s.backfill.drain(..).partition(|j| pred(j));
        s.backfill = kept.into();
        removed
    }

    fn live_in_flight(s: &State<T>) -> bool {
        matches!(s.in_flight, Some((_, k)) if k != JobKind::Backfill)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Debug, Clone, PartialEq)]
    struct Job {
        ids: Vec<u64>,
        text: String,
    }

    fn job(id: u64, n: usize) -> Job {
        Job {
            ids: vec![id],
            text: vec![format!("w{id}"); n].join(" "),
        }
    }

    fn queue() -> TranslateQueue<Job> {
        TranslateQueue::new(
            |j: &Job| j.text.clone(),
            |a: &Job, b: &Job| Job {
                ids: a.ids.iter().chain(&b.ids).copied().collect(),
                text: format!("{} {}", a.text, b.text),
            },
        )
    }

    fn ids<T>(o: &Option<Entry<T>>) -> Option<&T> {
        o.as_ref().map(|e| &e.job)
    }

    #[test]
    fn keeps_one_in_flight_and_one_waiting() {
        let q = queue();
        assert_eq!(q.offer_live(job(1, 20)), Offer::Queued);
        let first = q.next(0).unwrap();
        assert_eq!(first.kind, JobKind::Live);
        assert_eq!(q.pending(), 1);
        assert_eq!(q.offer_live(job(2, 25)), Offer::Queued);
        assert_eq!(q.pending(), 2);
        // A third arrives while the second waits, 50 words together > 40: the second is skipped.
        match q.offer_live(job(3, 25)) {
            Offer::Skipped {
                skipped,
                combined_words,
            } => {
                assert_eq!(skipped.ids, vec![2]);
                assert_eq!(combined_words, 50);
            }
            other => panic!("{other:?}"),
        }
        assert_eq!(q.pending(), 2);
        assert_eq!(q.backfill_count(), 1);
        assert!(!q.finish(first));
        // Live before backfill, even when it is very quiet.
        let second = q.next(u64::MAX).unwrap();
        assert_eq!(second.job.ids, vec![3]);
        assert_eq!(second.kind, JobKind::Live);
    }

    #[test]
    fn merges_short_sentences() {
        let q = queue();
        q.offer_live(job(1, 30));
        let first = q.next(0).unwrap();
        q.offer_live(job(2, 12));
        assert!(matches!(
            q.offer_live(job(3, 10)),
            Offer::Merged { words: 22, .. }
        ));
        // Another short one still merges (≤ 40 in total).
        assert!(matches!(q.offer_live(job(4, 18)), Offer::Merged { .. }));
        // Then it's over the limit: the whole merged sentence goes to backfill.
        match q.offer_live(job(5, 5)) {
            Offer::Skipped { skipped, .. } => assert_eq!(skipped.ids, vec![2, 3, 4]),
            other => panic!("{other:?}"),
        }
        q.finish(first);
        assert_eq!(q.next(0).unwrap().job.ids, vec![5]);
        assert_eq!(q.pending(), 1);
        assert_eq!(q.backfill_count(), 1);
    }

    #[test]
    fn backfill_waits_for_quiet_and_goes_in_order() {
        let q = queue();
        q.offer_live(job(1, 30));
        let a = q.next(0).unwrap();
        q.offer_live(job(2, 30));
        q.offer_live(job(3, 30)); // 2 → backfill
        q.offer_live(job(4, 30)); // 3 → backfill
        q.finish(a);
        let b = q.next(0).unwrap();
        assert_eq!(b.job.ids, vec![4]);
        q.finish(b);
        assert_eq!(q.backfill_count(), 2);
        assert!(q.next(1_999).is_none());
        let c = q.next(2_000).unwrap();
        assert_eq!(c.kind, JobKind::Backfill);
        assert_eq!(c.job.ids, vec![2]);
        assert_eq!(q.pending(), 0);
        assert!(!q.live_busy());
        assert!(q.try_commit(&c));
        assert!(!q.finish(c));
        assert_eq!(ids(&q.next(u64::MAX)).unwrap().ids, vec![3]);
    }

    #[test]
    fn live_sentence_interrupts_backfill() {
        let q = queue();
        q.offer_live(job(1, 30));
        let a = q.next(0).unwrap();
        q.offer_live(job(2, 30));
        q.offer_live(job(3, 30)); // 2 → backfill
        q.finish(a);
        let b = q.next(0).unwrap();
        q.finish(b);
        let fill = q.next(5_000).unwrap();
        assert_eq!(fill.kind, JobKind::Backfill);
        // No cancel while no live sentence waits.
        let mut cancels = 0;
        assert!(!q.cancel_backfill_for_live(|| cancels += 1));
        q.offer_live(job(4, 10));
        assert!(q.cancel_backfill_for_live(|| cancels += 1));
        assert!(!q.cancel_backfill_for_live(|| cancels += 1));
        assert_eq!(cancels, 1);
        assert!(!q.try_commit(&fill));
        assert!(q.finish(fill));
        // Back at the front; the quiet time needed doubles.
        assert_eq!(q.backfill_count(), 1);
        assert_eq!(q.backfill_idle_ms(), 4_000);
        let live = q.next(0).unwrap();
        assert_eq!(live.job.ids, vec![4]);
        q.finish(live);
        assert!(q.next(3_999).is_none());
        let again = q.next(4_000).unwrap();
        assert_eq!(again.job.ids, vec![2]);
        assert!(q.try_commit(&again));
        // A committed result is not cancelled any more.
        q.offer_live(job(5, 10));
        assert!(!q.cancel_backfill_for_live(|| cancels += 1));
        assert!(!q.finish(again));
        assert_eq!(q.backfill_idle_ms(), 2_000);
        assert_eq!(q.backfill_count(), 0);
    }

    #[test]
    fn idle_backoff_is_capped() {
        let q = queue();
        q.offer_live(job(1, 30));
        let a = q.next(0).unwrap();
        q.offer_live(job(2, 30));
        q.offer_live(job(3, 30));
        q.finish(a);
        q.finish(q.next(0).unwrap());
        for i in 0..4 {
            let fill = q.next(u64::MAX).unwrap();
            q.offer_live(job(10 + i, 5));
            assert!(q.cancel_backfill_for_live(|| {}));
            assert!(q.finish(fill));
            q.finish(q.next(0).unwrap());
        }
        assert_eq!(q.backfill_idle_ms(), BACKFILL_IDLE_MAX_MS);
    }

    #[test]
    fn manual_jobs_are_never_skipped() {
        let q = queue();
        for i in 1..=3 {
            q.offer_manual(job(i, 30));
        }
        assert_eq!(q.pending(), 3);
        let mut got = Vec::new();
        while let Some(e) = q.next(0) {
            got.push(e.job.ids[0]);
            q.finish(e);
        }
        assert_eq!(got, vec![1, 2, 3]);
        assert_eq!(q.backfill_count(), 0);
    }

    #[test]
    fn removes_old_session_backfill() {
        let q = queue();
        q.offer_live(job(1, 30));
        let a = q.next(0).unwrap();
        q.offer_live(job(2, 30));
        q.offer_live(job(3, 30));
        q.offer_live(job(4, 30));
        q.finish(a);
        assert_eq!(q.backfill_count(), 2);
        let removed = q.remove_backfill(|j| j.ids == vec![2]);
        assert_eq!(removed.len(), 1);
        assert_eq!(removed[0].ids, vec![2]);
        assert_eq!(q.backfill_count(), 1);
    }

    #[test]
    fn no_sentence_is_lost_across_threads() {
        let q = std::sync::Arc::new(queue());
        let producer = {
            let q = q.clone();
            std::thread::spawn(move || {
                for i in 0..200 {
                    q.offer_live(job(i, 3 + (i as usize % 30)));
                }
            })
        };
        let mut seen = Vec::new();
        loop {
            if let Some(e) = q.next(u64::MAX) {
                seen.extend(e.job.ids.iter().copied());
                q.finish(e);
            } else if producer.is_finished() && q.pending() == 0 && q.backfill_count() == 0 {
                break;
            } else {
                std::thread::yield_now();
            }
        }
        producer.join().unwrap();
        seen.sort_unstable();
        assert_eq!(seen, (0..200).collect::<Vec<_>>());
    }
}
