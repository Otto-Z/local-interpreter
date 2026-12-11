/// Average incremental translation time from which the fluid step grows to 4 / 5 words.
pub const SLOW_4_MS: f64 = 1000.0;
pub const SLOW_5_MS: f64 = 1500.0;
/// Stepping back down needs the average this much below the threshold (no flapping).
pub const HYSTERESIS_MS: f64 = 200.0;

/// How many new words trigger the next incremental translation in fluid mode.
///
/// Three words by default; when recent incremental translations get slow (throttling, longer
/// sentences) the step grows to 4–5 words — fewer translations, less heat — and comes back once
/// they are fast again. Only measured translation time counts: the tablet caps its CPU frequency
/// within half a minute and keeps it there, so pacing by the cap would mean 4 words all class
/// long even when translation keeps up. The cap is only recorded for the log.
#[derive(Debug, Clone)]
pub struct FluidPacer {
    base: u32,
    max_step: u32,
    min_gap_ms: i64,
    step: u32,
    ema_ms: f64,
    cap_ratio: f32,
    last_change_at: i64,
}

/// A step change, for the log.
#[derive(Debug, Clone, PartialEq)]
pub struct PacerChange {
    pub from: u32,
    pub to: u32,
    pub average_ms: u64,
    /// CPU frequency cap / maximum, as a percentage.
    pub cap_percent: u32,
}

impl std::fmt::Display for PacerChange {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "{}→{} 翻译均值={}ms 频率上限={}%",
            self.from, self.to, self.average_ms, self.cap_percent
        )
    }
}

impl Default for FluidPacer {
    fn default() -> Self {
        Self::new(3, 5, 6_000)
    }
}

impl FluidPacer {
    pub fn new(base: u32, max_step: u32, min_gap_ms: i64) -> Self {
        Self {
            base,
            max_step: max_step.max(base),
            min_gap_ms,
            step: base,
            ema_ms: 0.0,
            cap_ratio: 1.0,
            last_change_at: i64::MIN / 2,
        }
    }

    pub fn step(&self) -> u32 {
        self.step
    }

    /// Exponential average of recent incremental translation times; 0 before the first one.
    pub fn ema_ms(&self) -> f64 {
        self.ema_ms
    }

    pub fn cap_ratio(&self) -> f32 {
        self.cap_ratio
    }

    /// Expected time of the next incremental translation (900 ms before any measurement).
    pub fn expected_ms(&self) -> u64 {
        if self.ema_ms <= 0.0 {
            900
        } else {
            self.ema_ms as u64
        }
    }

    /// Records one incremental translation; returns the change if the step changed.
    pub fn on_translate(&mut self, ms: u64, now_ms: i64) -> Option<PacerChange> {
        self.ema_ms = if self.ema_ms <= 0.0 {
            ms as f64
        } else {
            self.ema_ms * 0.7 + ms as f64 * 0.3
        };
        self.reevaluate(now_ms)
    }

    /// Records the current CPU frequency cap ratio (log only).
    pub fn on_cap(&mut self, ratio: f32) {
        self.cap_ratio = ratio;
    }

    fn reevaluate(&mut self, now_ms: i64) -> Option<PacerChange> {
        let level = |slow5: f64, slow4: f64| {
            if self.ema_ms >= slow5 {
                5
            } else if self.ema_ms >= slow4 {
                4
            } else {
                self.base
            }
        };
        let up = level(SLOW_5_MS, SLOW_4_MS);
        let down = level(SLOW_5_MS - HYSTERESIS_MS, SLOW_4_MS - HYSTERESIS_MS);
        let target = if up > self.step {
            up
        } else if down < self.step {
            down
        } else {
            self.step
        }
        .clamp(self.base, self.max_step);
        if target == self.step || now_ms - self.last_change_at < self.min_gap_ms {
            return None;
        }
        let change = PacerChange {
            from: self.step,
            to: target,
            average_ms: self.ema_ms as u64,
            cap_percent: (self.cap_ratio * 100.0) as u32,
        };
        self.step = target;
        self.last_change_at = now_ms;
        Some(change)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn starts_at_three_and_slows_down_when_translation_gets_slow() {
        let mut p = FluidPacer::default();
        assert_eq!(p.step(), 3);
        assert!(p.on_translate(500, 0).is_none());
        // Average past 1000 ms → 4 words.
        let mut t = 5_000;
        while p.step() == 3 {
            p.on_translate(1200, t);
            t += 1_000;
        }
        assert_eq!(p.step(), 4);
        // Consistently slow → 5 words.
        while p.step() == 4 {
            p.on_translate(1800, t);
            t += 1_000;
        }
        assert_eq!(p.step(), 5);
        // Never more than 5.
        for _ in 0..20 {
            p.on_translate(4000, t);
            t += 10_000;
        }
        assert_eq!(p.step(), 5);
        // Fast again → back to 3 eventually.
        for _ in 0..20 {
            p.on_translate(300, t);
            t += 10_000;
        }
        assert_eq!(p.step(), 3);
    }

    #[test]
    fn changes_are_rate_limited_and_have_hysteresis() {
        let mut p = FluidPacer::new(3, 5, 4_000);
        p.on_translate(1000, 10_000);
        assert_eq!(p.step(), 4);
        // No change within 4 s, even when fast already.
        for _ in 0..10 {
            p.on_translate(300, 11_000);
        }
        assert_eq!(p.step(), 4);
        // After the gap: back to 3.
        assert!(p.on_translate(300, 15_000).is_some());
        assert_eq!(p.step(), 3);
        // Average between the down and up thresholds (800–1000 ms) keeps the step.
        let mut q = FluidPacer::new(3, 5, 0);
        q.on_translate(1100, 0);
        assert_eq!(q.step(), 4);
        q.on_translate(500, 1);
        assert!((q.ema_ms() - 920.0).abs() < 0.001);
        assert_eq!(q.step(), 4);
    }

    #[test]
    fn low_frequency_cap_alone_does_not_slow_down() {
        let mut p = FluidPacer::new(3, 5, 0);
        p.on_cap(0.55);
        assert!(p.on_translate(600, 0).is_none());
        assert_eq!(p.step(), 3);
        assert!((p.cap_ratio() - 0.55).abs() < 1e-4);
        let change = p.on_translate(2000, 1).unwrap();
        assert_eq!(p.step(), 4);
        assert!(change.to_string().contains("频率上限=55%"), "{change}");
    }

    #[test]
    fn expected_time_defaults_before_first_measurement() {
        let mut p = FluidPacer::default();
        assert_eq!(p.expected_ms(), 900);
        p.on_translate(600, 0);
        assert_eq!(p.expected_ms(), 600);
    }
}
