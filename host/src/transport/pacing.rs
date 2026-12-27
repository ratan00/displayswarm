//! Clears a backlog of frames on a device that is wired by USB.
//!
//! A tablet that only just keeps up with the frame rate never works off the
//! frames that pile up in its decoder after a hiccup: new ones arrive as fast
//! as old ones are shown, so every frame stays late (measured on a Galaxy Tab
//! S6 Lite: 120-230 ms at 60 fps with almost nothing being sent, 73 ms at
//! 47 fps). Fewer bits do not help there; fewer frames do. So the frame rate is
//! lowered until the delay is gone, then raised again. A device that falls
//! behind again soon stays at the lower rate for a while, and one whose delay
//! does not react is left alone: its delay is not a backlog.

/// A delay above this (two seconds in a row) is taken for a backlog.
const HIGH_MS: u32 = 100;
/// The backlog is gone below this.
const CLEAR_MS: u32 = 85;
/// Seconds at the lower rate to find out whether it helps.
const DRAIN_SECS: u32 = 5;
/// Falling behind again within this many seconds means the full rate is too much.
const RELAPSE_SECS: u32 = 30;
/// Seconds to stay at the lower rate after a relapse; doubles up to the maximum.
const SETTLE_SECS: u32 = 60;
const SETTLE_MAX_SECS: u32 = 480;
/// Seconds to leave a device alone whose delay did not react.
const GIVE_UP_SECS: u32 = 300;
const MIN_FPS: u32 = 24;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Phase {
    /// Full rate; the seconds since the last drain ended, if there was one.
    Full { since_drain: Option<u32> },
    /// Lower rate, waiting for the delay to fall from `from_ms`.
    Draining { secs: u32, from_ms: u32, settle: bool },
    /// Lower rate, kept for `left` more seconds.
    Settled { left: u32 },
    /// Full rate, and no attempts for `left` more seconds.
    GivenUp { left: u32 },
}

#[derive(Debug)]
pub struct BacklogPacer {
    phase: Phase,
    streak: u32,
    settle_secs: u32,
}

impl Default for BacklogPacer {
    fn default() -> Self {
        Self { phase: Phase::Full { since_drain: None }, streak: 0, settle_secs: SETTLE_SECS }
    }
}

impl BacklogPacer {
    /// Feeds one second of observations: the device's capture-to-screen delay
    /// and the frame rate sent. `Some(fps)` when the frame rate limit changes
    /// (0 = no limit).
    pub fn update(&mut self, latency_ms: Option<u32>, fps: u32) -> Option<u32> {
        // 0 = nothing was shown in that second: says nothing about a backlog.
        let ms = latency_ms.filter(|ms| *ms > 0)?;
        self.streak = if ms > HIGH_MS { self.streak + 1 } else { 0 };
        match self.phase {
            Phase::Full { since_drain } => {
                let since_drain = since_drain.map(|s| s + 1);
                self.phase = Phase::Full { since_drain };
                let limit = fps * 3 / 4;
                if self.streak < 2 || limit < MIN_FPS {
                    return None;
                }
                let settle = since_drain.is_some_and(|s| s <= RELAPSE_SECS);
                if !settle {
                    self.settle_secs = SETTLE_SECS;
                }
                self.phase = Phase::Draining { secs: 0, from_ms: ms, settle };
                Some(limit)
            }
            Phase::Draining { secs, from_ms, settle } => {
                let secs = secs + 1;
                // The first second still holds frames from before the change.
                let helped = ms < CLEAR_MS || (secs >= DRAIN_SECS && ms <= from_ms / 4 * 3);
                if secs >= 2 && helped {
                    if settle {
                        self.phase = Phase::Settled { left: self.settle_secs };
                        self.settle_secs = (self.settle_secs * 2).min(SETTLE_MAX_SECS);
                        return None;
                    }
                    self.phase = Phase::Full { since_drain: Some(0) };
                    self.streak = 0;
                    return Some(0);
                }
                if secs >= DRAIN_SECS {
                    self.phase = Phase::GivenUp { left: GIVE_UP_SECS };
                    return Some(0);
                }
                self.phase = Phase::Draining { secs, from_ms, settle };
                None
            }
            Phase::Settled { left } => {
                if left > 1 {
                    self.phase = Phase::Settled { left: left - 1 };
                    return None;
                }
                self.phase = Phase::Full { since_drain: Some(0) };
                self.streak = 0;
                Some(0)
            }
            Phase::GivenUp { left } => {
                self.phase = if left > 1 { Phase::GivenUp { left: left - 1 } } else { Phase::Full { since_drain: None } };
                None
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A device that shows `can` frames a second: what it does not get shown
    /// queues up, as far as `QUEUE` frames.
    struct Tablet {
        can: u32,
        queued: u32,
        limit: u32,
    }
    const QUEUE: u32 = 9;

    impl Tablet {
        fn second(&mut self, p: &mut BacklogPacer) -> u32 {
            let fps = if self.limit == 0 { 60 } else { self.limit };
            self.queued = (self.queued + fps).saturating_sub(self.can).min(QUEUE);
            let ms = 50 + self.queued * 1000 / 60;
            if let Some(l) = p.update(Some(ms), fps) {
                self.limit = l;
            }
            ms
        }
    }

    #[test]
    fn a_backlog_is_drained_and_the_full_rate_comes_back() {
        // Exactly keeps up: without help the backlog would stay for good.
        let mut t = Tablet { can: 60, queued: QUEUE, limit: 0 };
        let mut p = BacklogPacer::default();
        assert_eq!(t.second(&mut p), 200);
        t.second(&mut p);
        assert_eq!(t.limit, 45, "two late seconds: fewer frames");
        for _ in 0..4 {
            t.second(&mut p);
        }
        assert_eq!((t.limit, t.queued), (0, 0));
        for _ in 0..600 {
            assert_eq!(t.second(&mut p), 50, "and it stays clear");
        }
        assert_eq!(t.limit, 0);
    }

    #[test]
    fn a_device_that_cannot_keep_up_stays_at_the_lower_rate_ever_longer() {
        let mut t = Tablet { can: 57, queued: QUEUE, limit: 0 };
        let mut p = BacklogPacer::default();
        let (mut late, mut changes, mut last) = (0, 0, 0);
        for _ in 0..1800 {
            late += (t.second(&mut p) > HIGH_MS) as u32;
            changes += (t.limit != last) as u32;
            last = t.limit;
        }
        assert!(late < 60, "{late} late seconds in half an hour");
        assert!(changes < 30, "{changes} changes");
    }

    #[test]
    fn a_delay_that_does_not_react_is_left_alone() {
        let mut p = BacklogPacer::default();
        let mut limits = Vec::new();
        for _ in 0..200 {
            limits.extend(p.update(Some(150), 60));
        }
        assert_eq!(limits, vec![45, 0], "one try, then the full rate");
    }

    #[test]
    fn spikes_silence_and_slow_streams_change_nothing() {
        let mut p = BacklogPacer::default();
        for ms in [40, 400, 40, 400, 40] {
            assert_eq!(p.update(Some(ms), 60), None);
        }
        for _ in 0..10 {
            assert_eq!(p.update(None, 60), None);
            assert_eq!(p.update(Some(0), 0), None);
            assert_eq!(p.update(Some(300), 20), None, "too few frames to take any away");
        }
    }
}
