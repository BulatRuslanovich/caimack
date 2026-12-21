// SPDX-License-Identifier: AGPL-3.0-only

//! Per-account history. Input is ordered, one terminal event per listening
//! attempt. Neither queue receipts nor an automatic replay count as a vote.

use std::collections::HashMap;
use uuid::Uuid;

use crate::TrackSignal;
use crate::listening::{self, End, Grade};

const DAY: i64 = 86_400;
const IDLE: i64 = 20 * 60;

#[derive(Clone, Copy)]
pub struct Listen {
    pub track: Uuid,
    pub session: Uuid,
    pub at: i64,
    pub end: End,
    pub seconds: i32,
    pub duration: i32,
    pub browsed: bool,
    pub radio: bool,
    pub same_period: bool,
}

pub fn decay(age: i64) -> f64 {
    0.5_f64.powf(age.max(0) as f64 / (45 * DAY) as f64)
}

impl Listen {
    pub fn record(self, signal: &mut TrackSignal, now: i64) -> Option<Grade> {
        let age = now.saturating_sub(self.at);
        let grade = listening::grade(self.end, self.seconds, self.duration);
        signal.last_played = Some(self.at);
        let threshold = 30.min(self.duration.saturating_sub(1).max(1));
        if self.seconds >= threshold && self.duration > 0 {
            signal.plays += 1;
            if age < 7 * DAY {
                signal.recent_plays = signal.recent_plays.saturating_add(1);
            }
        }
        let grade = grade?;
        let vote = match grade {
            Grade::NearComplete => {
                // Both players can emit "replayed" merely on encountering a
                // track again. Only reward a confirmed return outside radio.
                let returning = self.browsed && !self.radio && signal.near_completions > 0;
                signal.near_completions += 1;
                signal.last_success = Some(self.at);
                signal.recent_skips = 0;
                if returning {
                    1.4
                } else if self.browsed {
                    1.15
                } else {
                    1.0
                }
            }
            Grade::Partial => 0.3,
            Grade::EarlySkip => {
                if !self.browsed {
                    signal.early_skips += 1;
                }
                signal.last_skip = Some(self.at);
                if age < 21 * DAY {
                    signal.recent_skips = signal.recent_skips.saturating_add(1);
                }
                if self.browsed || self.seconds < 3 { -0.05 } else { -0.1 }
            }
        };
        signal.score += vote * decay(age);
        if self.same_period {
            signal.time_score += vote * decay(age);
        }
        Some(grade)
    }
}

#[derive(Clone, Debug, Default)]
pub struct Sequences(HashMap<(Uuid, Uuid), f64>);

impl Sequences {
    pub fn bonus(&self, from: Uuid, to: Uuid) -> f64 {
        let support = self.0.get(&(from, to)).copied().unwrap_or_default();
        0.10 * support / (support + 2.0)
    }
}

#[derive(Default)]
pub struct Transitions {
    last: HashMap<Uuid, (Uuid, i64)>,
    pairs: HashMap<(Uuid, Uuid), (i64, u32, f64)>,
}

impl Transitions {
    pub fn interrupt(&mut self, session: Uuid) {
        self.last.remove(&session);
    }

    /// An intervening skip, interruption or long break breaks the chain.
    /// Automatic plays alone must not teach the radio to repeat its own pairs.
    pub fn observe(&mut self, play: Listen, grade: Option<Grade>, now: i64) {
        if play.session.is_nil() || grade != Some(Grade::NearComplete) {
            self.last.remove(&play.session);
            return;
        }
        let Some((from, at)) = self.last.insert(play.session, (play.track, play.at)) else { return };
        let gap = play.at - at;
        if play.radio || from == play.track || !(1..IDLE).contains(&gap) {
            return;
        }
        let edge = self.pairs.entry((from, play.track)).or_default();
        // One observation per episode prevents a looping queue from dominating.
        if edge.1 == 0 || play.at - edge.0 >= IDLE {
            edge.0 = play.at;
            edge.1 += 1;
            edge.2 += decay(now - play.at);
        }
    }

    pub fn finish(self) -> Sequences {
        Sequences(
            self.pairs
                .into_iter()
                .filter_map(|(pair, (_, count, support))| (count >= 2).then_some((pair, support)))
                .collect(),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::taste::Preference;

    fn play(id: u128, at: i64) -> Listen {
        Listen {
            track: Uuid::from_u128(id),
            session: Uuid::from_u128(42),
            at,
            end: End::Completed,
            seconds: 180,
            duration: 200,
            browsed: true,
            radio: false,
            same_period: true,
        }
    }

    #[test]
    fn only_a_confirmed_return_gets_extra_weight_and_recovers_from_fatigue() {
        let mut signal = TrackSignal::default();
        assert_eq!(signal.preference(), Preference::New);
        let now = 5 * DAY;
        let first = play(1, now - 60);
        let skipped = Listen { end: End::Skipped, seconds: 4, ..first };
        skipped.record(&mut signal, now);
        assert!(signal.score < 0.0);
        assert_eq!(signal.preference(), Preference::Uncertain);
        first.record(&mut signal, now);
        assert_eq!(signal.preference(), Preference::Familiar);
        first.record(&mut signal, now);
        assert_eq!(signal.preference(), Preference::Loved);
        assert!(signal.time_bonus() > 0.0);
        let loved = signal.fatigue(now + 2 * DAY);
        for at in [now - 4, now - 2] {
            Listen { at, ..skipped }.record(&mut signal, now);
        }
        assert_eq!(signal.preference(), Preference::Tired);
        let tired = signal.fatigue(now + 2 * DAY);
        assert!(tired > loved);
        assert_eq!(signal.fatigue(now + 22 * DAY), 0.0);
        let mut automatic = signal;
        let resumed = play(1, now);
        resumed.record(&mut signal, now);
        Listen { browsed: false, radio: true, ..resumed }.record(&mut automatic, now);
        assert!(signal.score > automatic.score);
        assert_eq!(signal.preference(), Preference::Loved);
        assert_eq!(signal.recent_skips, 0);
        assert!(signal.fatigue(now + 2 * DAY) < tired);
        assert_eq!(signal.fatigue(now + 3 * DAY), 0.0);
    }

    #[test]
    fn repeated_successful_pairs_are_directional_and_isolated() {
        let mut transitions = Transitions::default();
        let now = 3 * DAY;
        for at in [DAY, 2 * DAY] {
            let from = play(1, at);
            let next = play(2, at + 200);
            transitions.observe(from, Some(Grade::NearComplete), now);
            transitions.observe(next, Some(Grade::NearComplete), now);
            transitions.observe(Listen { radio: true, ..play(3, at + 400) }, Some(Grade::NearComplete), now);
            transitions.observe(
                Listen { session: Uuid::from_u128(100), ..play(4, at + 500) },
                Some(Grade::NearComplete),
                now,
            );
            transitions.observe(play(5, at + 600), Some(Grade::EarlySkip), now);
            transitions.observe(play(6, at + 800), Some(Grade::NearComplete), now);
            transitions.observe(play(7, at + 2500), Some(Grade::NearComplete), now);
        }
        let pairs = transitions.finish();
        assert_eq!(pairs.0.len(), 1);
        assert!(pairs.bonus(Uuid::from_u128(1), Uuid::from_u128(2)) > 0.04);
        assert_eq!(pairs.bonus(Uuid::from_u128(2), Uuid::from_u128(1)), 0.0);
    }

    #[test]
    fn a_loop_in_one_episode_cannot_train_a_sequence() {
        let mut transitions = Transitions::default();
        for n in 0..6 {
            transitions.observe(play(1 + (n % 2) as u128, n * 100), Some(Grade::NearComplete), DAY);
        }
        assert!(transitions.finish().0.is_empty());
    }
}
