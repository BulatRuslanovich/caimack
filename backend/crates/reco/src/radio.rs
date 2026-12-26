// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::{HashMap, HashSet};

use uuid::Uuid;

use serde::Serialize;

use crate::calibration;
use crate::random::{self, Rng};
use crate::rules::Verdict;
use crate::session::Session;
use crate::snapshot::Snapshot;
use crate::taste::{self, Listener, Taste};
use crate::transition;
use crate::vector::dot;

const ANCHOR_CANDIDATES: usize = 20;
const ANCHOR_TEMPERATURE: f64 = 0.08;

const STUCK_WINDOW: usize = 5;
const STUCK_REPEATS: usize = 3;
const RECENT_ARTIST_WINDOW: usize = 10;
const RECENT_ARTIST_PENALTY: f64 = 0.5;

const WARM_TRACKS: usize = 10;
const POOL: usize = 150;
const PLAYLIST_SEEDS: usize = 5;
const SECTION_WEIGHT: f64 = 0.35;
const SPECIAL_POOL: usize = 20;
const SPECIAL_MARGIN: f32 = 0.10;
const MONTH: i64 = 30 * 86_400;
const LOOKAHEAD_BATCH: usize = 20;
const ADJACENT_ARTIST_PENALTY: f64 = 0.5;
pub const POLICY_VERSION: i32 = 4;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Focus {
    #[default]
    Balanced,
    Closer,
    Wider,
}

pub type SectionLoader<'a> = dyn Fn(&[Uuid]) -> HashMap<Uuid, Vec<f32>> + 'a;

#[derive(Default)]
pub struct RadioRequest<'a> {
    pub seed: Option<Uuid>,

    pub queue: &'a [Uuid],

    pub recent: &'a [Uuid],
    pub session: Option<&'a Session>,
    pub limit: usize,
    pub focus: Focus,
    pub transition_from: Option<Uuid>,
    pub model: Option<&'a crate::ranker::Model>,
    pub load_sections: Option<&'a SectionLoader<'a>>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Serialize)]
pub struct Features {
    pub similarity: f32,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub similarity_rank: Option<f32>,
    pub fit: f32,
    pub behaviour: f32,
    pub transition: f32,
    pub sameness: f32,
    pub weight: f32,
    pub session: f32,
    pub preference: f32,
    pub fatigue: f32,
    pub time_fit: f32,
    pub tempo_fit: f32,
    pub sequence: f32,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub section_rank: Option<f32>,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RadioPick {
    pub row: usize,
    pub explore: bool,
    pub score: f32,
    pub features: Features,
    pub category: Category,
    pub reference_score: f32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Category {
    Familiar,
    Resurface,
    Fresh,
    Adjacent,
}

impl Category {
    pub fn key(self) -> &'static str {
        match self {
            Self::Familiar => "familiar",
            Self::Resurface => "resurface",
            Self::Fresh => "fresh",
            Self::Adjacent => "adjacent",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct RadioBatch {
    pub anchor: Option<usize>,

    pub moved: bool,
    pub picks: Vec<RadioPick>,
}

#[derive(Debug, Clone, Copy)]
struct Weights {
    similarity: f64,
    fit: f64,
    behaviour: f64,
    sameness: f64,
}

fn weights(taste: bool, focus: Focus) -> Weights {
    let base = match taste {
        false => Weights { similarity: 0.85, fit: 0.0, behaviour: 0.0, sameness: 0.3 },
        true => Weights { similarity: 0.55, fit: 0.2, behaviour: 0.1, sameness: 0.3 },
    };
    match focus {
        Focus::Balanced => base,
        Focus::Closer => Weights { similarity: base.similarity + 0.25, fit: base.fit * 0.5, sameness: 0.1, ..base },
        Focus::Wider => Weights {
            similarity: base.similarity * 0.6,
            fit: base.fit + 0.15,
            behaviour: base.behaviour + 0.05,
            sameness: 0.5,
        },
    }
}

#[derive(Debug, Clone, Copy)]
struct Candidate {
    row: usize,
    tie: u64,
    base: f64,
    features: Features,
    category: Category,
}

impl Candidate {
    fn similarity(&self) -> f32 {
        self.features.similarity_rank.unwrap_or(self.features.similarity)
    }
}

pub fn next(snapshot: &Snapshot, listener: &Listener, taste: &Taste, request: &RadioRequest<'_>) -> RadioBatch {
    rank(snapshot, listener, taste, request, &[], &[])
}

pub fn for_playlist(
    snapshot: &Snapshot,
    listener: &Listener,
    taste: &Taste,
    request: &RadioRequest<'_>,
    members: &[Uuid],
) -> (RadioBatch, usize) {
    let mut seen = HashSet::new();
    let mut rows = Vec::new();
    for row in members.iter().filter_map(|&id| snapshot.row_of(id)) {
        if !seen.contains(&row) {
            seen.extend(snapshot.clones(row));
            rows.push(row);
        }
    }
    let count = rows.len().min(PLAYLIST_SEEDS);
    if count == 0 {
        return (RadioBatch::default(), 0);
    }
    let seeds: Vec<_> =
        if count == 1 { rows } else { (0..count).map(|idx| rows[idx * (rows.len() - 1) / (count - 1)]).collect() };
    let seeded = RadioRequest { seed: Some(snapshot.meta(seeds[0]).track_id), ..*request };
    (rank(snapshot, listener, taste, &seeded, members, &seeds), count)
}

fn rank(
    snapshot: &Snapshot,
    listener: &Listener,
    taste: &Taste,
    request: &RadioRequest<'_>,
    members: &[Uuid],
    playlist_seeds: &[usize],
) -> RadioBatch {
    if snapshot.is_empty() || request.limit == 0 {
        return RadioBatch::default();
    }
    let mut rng =
        Rng::new(random::seed(listener.user, "radio", listener.now) ^ random::mix(request.queue.len() as u64));
    let empty_session = Session::default();
    let session = request.session.unwrap_or(&empty_session);

    let mut excluded: HashSet<usize> = HashSet::new();
    let rejected = listener.tracks.iter().filter(|(_, signal)| signal.rejected()).map(|(id, _)| *id);
    for track in request
        .queue
        .iter()
        .chain(request.recent)
        .chain(members)
        .copied()
        .chain(request.seed)
        .chain(request.transition_from)
        .chain(rejected)
    {
        if let Some(row) = snapshot.row_of(track) {
            excluded.extend(snapshot.clones(row));
        }
    }
    if !listener.rules.is_empty() {
        excluded
            .extend((0..snapshot.len()).filter(|&row| listener.rules.verdict(snapshot.meta(row)) == Verdict::Blocked));
    }

    let heard = if session.heard.is_empty() { request.queue } else { &session.heard };
    let tail: Vec<usize> =
        heard.iter().filter(|&&id| Some(id) != request.seed).filter_map(|&id| snapshot.row_of(id)).collect();
    let tail = &tail[tail.len().saturating_sub(RECENT_ARTIST_WINDOW)..];

    // Recover automatic continuations without replacing a newly chosen song or playlist.
    let explicit = request.seed.is_some_and(|seed| Some(seed) != session.current);
    let recovering = session.skip_streak >= 2 && !explicit && playlist_seeds.is_empty();
    let seed = if recovering { session.last_good } else { request.seed };
    let seed = seed.and_then(|seed| snapshot.row_of(seed));
    let (anchor, moved) = match seed {
        Some(seeded) if !playlist_seeds.is_empty() || (explicit && request.queue.is_empty()) => (Some(seeded), false),
        Some(seeded) => match stuck(snapshot, seeded, tail) {
            Some(seed_artists) if !taste.is_empty() => {
                let other = other_mode(taste, snapshot.vector(seeded), &mut rng);
                let skip = |row: usize| snapshot.meta(row).artists.iter().any(|a| seed_artists.contains(a));
                match taste_anchor(snapshot, &taste.modes[other].centre, &excluded, &mut rng, skip) {
                    Some(fresh) => (Some(fresh), true),
                    None => (Some(seeded), false),
                }
            }
            _ => (Some(seeded), false),
        },
        None if !taste.is_empty() => {
            let mode = pick_mode(taste, &mut rng);
            (taste_anchor(snapshot, &taste.modes[mode].centre, &excluded, &mut rng, |_| false), false)
        }
        None => {
            let open: Vec<usize> = (0..snapshot.len()).filter(|row| !excluded.contains(row)).collect();
            if open.is_empty() {
                return RadioBatch::default();
            }
            (Some(open[rng.below(open.len())]), false)
        }
    };
    let Some(anchor) = anchor else { return RadioBatch::default() };
    excluded.extend(snapshot.clones(anchor));
    // A computed anchor has not played. A one-song catalog (including copies)
    // should still produce one recommendation, never the caller's own seed.
    let only_anchor = seed.is_none() && excluded.len() == snapshot.len();
    if only_anchor {
        excluded.remove(&anchor);
    }

    let playlist_centre = (playlist_seeds.len() > 1).then(|| {
        let mut centre = vec![0.0; snapshot.dimension()];
        for &seed in playlist_seeds {
            for (sum, value) in centre.iter_mut().zip(snapshot.vector(seed)) {
                *sum += value;
            }
        }
        crate::vector::normalize(&mut centre);
        centre
    });
    let query = playlist_centre.as_deref().unwrap_or_else(|| snapshot.vector(anchor));
    // Keep the ranker's raw cosine input compatible with historical examples.
    let anchor_similarity = snapshot.similarities(query);
    let similarity_ranks = {
        // Seed copies, blocked songs and rejected tracks are not competitors.
        let mut candidates = anchor_similarity.clone();
        snapshot.adjust_affinities(query, &mut candidates);
        for &row in &excluded {
            candidates[row] = f32::NAN;
        }
        calibration::relative_scores(&candidates)
    };
    let mut recent_artists: HashSet<Uuid> = tail.iter().flat_map(|&row| snapshot.meta(row).artists.clone()).collect();
    if moved && let Some(seeded) = request.seed.and_then(|seed| snapshot.row_of(seed)) {
        recent_artists.extend(snapshot.meta(seeded).artists.iter().copied());
    }

    let mut weights = weights(!taste.is_empty(), request.focus);
    if recovering {
        weights.similarity *= 0.4;
    }
    // An explicitly chosen new seed takes precedence over an earlier session.
    let session_weight = if explicit { 0.15 } else { 0.65 };
    let previous = request.transition_from.and_then(|id| snapshot.row_of(id)).unwrap_or(anchor);
    let sequence_bonus = |from, to| {
        if session.skip_streak == 0 { listener.sequences.bonus(from, to) } else { 0.0 }
    };
    // Rotate equal personal recommendations without adding noise to the model's scores.
    let rotation = request.seed.is_none().then(|| random::seed(listener.user, "radio-ties", listener.day));
    let mut ranked: Vec<Candidate> = (0..snapshot.len())
        .filter(|row| !excluded.contains(row))
        .map(|row| {
            let meta = snapshot.meta(row);
            let signal = listener.tracks.get(&meta.track_id).copied().unwrap_or_default();
            let features = Features {
                similarity: anchor_similarity[row],
                similarity_rank: Some(similarity_ranks[row]),
                fit: taste.fit.get(row).copied().unwrap_or(0.0),
                #[expect(clippy::cast_possible_truncation, reason = "a score in [0, 1]")]
                behaviour: ((taste::behaviour(taste, &meta.artists, meta.genre_id) + 1.0) / 2.0) as f32,
                transition: 0.0,
                sameness: 0.0,
                #[expect(clippy::cast_possible_truncation, reason = "a weight in [0, 1]")]
                weight: listener.rules.weight(meta).unwrap_or(0.0) as f32,
                session: session.affinity(snapshot, row),
                preference: signal.preference_bonus() as f32,
                fatigue: signal.fatigue(listener.now) as f32,
                time_fit: signal.time_bonus() as f32,
                tempo_fit: session.tempo_fit(snapshot, row) as f32,
                sequence: request.transition_from.map_or(0.0, |from| sequence_bonus(from, meta.track_id) as f32),
                section_rank: None,
            };
            let mut base = weights.similarity * f64::from(features.similarity_rank.unwrap_or(features.similarity))
                + weights.fit * f64::from(features.fit)
                + weights.behaviour * f64::from(features.behaviour)
                + session_weight * f64::from(features.session);
            base += f64::from(features.preference + features.time_fit + features.sequence - features.fatigue);
            if !explicit {
                base += 0.05 * f64::from(features.tempo_fit);
            }
            let rule_weight = f64::from(features.weight).max(0.01);
            base = if base >= 0.0 { base * rule_weight } else { base / rule_weight };
            if meta.artists.iter().any(|artist| recent_artists.contains(artist)) {
                base -= base.abs() * (1.0 - RECENT_ARTIST_PENALTY);
            }
            let tie = rotation.map_or(row as u64, |salt| random::mix(random::hash(salt, meta.track_id.as_bytes())));
            Candidate { row, tie, base, features, category: category(listener, meta) }
        })
        .collect();
    ranked.sort_by(|a, b| b.base.total_cmp(&a.base).then(a.tie.cmp(&b.tie)));
    if !only_anchor
        && playlist_seeds.len() <= 1
        && !ranked.is_empty()
        && let Some(load) = request.load_sections
    {
        rank_sections(snapshot, anchor, &mut ranked, load);
    }

    let positive = listener.tracks.values().filter(|signal| signal.score > 0.0).count();
    let explore_ratio = session.exploration(positive < WARM_TRACKS);
    let size = request.limit.saturating_sub(usize::from(moved));
    #[expect(
        clippy::cast_possible_truncation,
        clippy::cast_sign_loss,
        clippy::cast_precision_loss,
        reason = "a small share"
    )]
    let mut explore_slots = (size as f64 * explore_ratio).round() as usize;
    let due = !moved && discovery_due(session, listener, request);
    if due {
        explore_slots = explore_slots.max(1);
    }
    let per_artist = if request.limit <= 6 { 1 } else { 2 };

    let mut picks: Vec<RadioPick> = Vec::with_capacity(request.limit);
    if moved {
        picks.push(RadioPick {
            row: anchor,
            explore: unheard(listener, snapshot.meta(anchor).track_id),
            score: 1.0,
            features: Features::default(),
            category: category(listener, snapshot.meta(anchor)),
            reference_score: 1.0,
        });
    }
    let mut sequence = Sequence::new(snapshot, per_artist);
    if moved {
        sequence.take(anchor);
    }

    let merit_floor = ranked.first().map_or(0.0, |candidate| candidate.base - 0.3);
    let floors = if request.seed.is_some() && !recovering {
        let nearest = ranked.iter().map(Candidate::similarity).fold(-1.0_f32, f32::max);
        match request.focus {
            Focus::Closer => [nearest - 0.15, nearest - 0.25, nearest - 0.35],
            Focus::Balanced => [nearest - 0.35, nearest - 0.45, nearest - 0.5],
            Focus::Wider => [-1.0; 3],
        }
    } else {
        [-1.0; 3]
    };
    let mut explored = 0;
    let mut fresh_used = false;
    let mut resurface_used = false;
    let special = session.skip_streak < 2;
    let model = request.model;
    let fresh: Vec<_> =
        ranked.iter().filter(|candidate| candidate.category == Category::Fresh).take(SPECIAL_POOL).collect();
    let resurfaces: Vec<_> =
        ranked.iter().filter(|candidate| candidate.category == Category::Resurface).take(SPECIAL_POOL).collect();
    while picks.len() < request.limit {
        let position = picks.len().saturating_sub(usize::from(moved));
        let lead_discovery = position == 0 && due;
        let discover = lead_discovery
            || (explored < explore_slots && (2 * position + 1) * explore_slots >= (2 * explored + 1) * size);
        let discovery_floor = if lead_discovery { merit_floor + 0.18 } else { merit_floor };
        // Exhaust each neighborhood before expanding. Even the final fallback
        // respects its sound boundary, artist caps, and duplicate exclusions.
        let pick = floors.iter().find_map(|&floor| {
            let choose = |discovery: Option<bool>, minimum: f64| {
                sequence.best(
                    ranked.iter().filter(|candidate| {
                        candidate.similarity() >= floor
                            && candidate.base >= minimum
                            && discovery
                                .is_none_or(|wanted| unheard(listener, snapshot.meta(candidate.row).track_id) == wanted)
                    }),
                    &weights,
                    model,
                )
            };
            let ordinary = discover
                .then(|| choose(Some(true), discovery_floor))
                .flatten()
                .or_else(|| choose(Some(false), merit_floor))
                .or_else(|| choose(None, merit_floor))
                .or_else(|| choose(None, f64::NEG_INFINITY))?;
            let is_discovery = unheard(listener, snapshot.meta(ordinary.row).track_id);
            let preferred = if special && discover && is_discovery && !fresh_used {
                fresh.as_slice()
            } else if special && !is_discovery && !resurface_used {
                resurfaces.as_slice()
            } else {
                &[]
            };
            Some(
                sequence
                    .best(
                        preferred
                            .iter()
                            .copied()
                            .filter(|candidate| candidate.similarity() >= floor && candidate.base >= discovery_floor),
                        &weights,
                        model,
                    )
                    .filter(|pick| pick.score >= ordinary.score - SPECIAL_MARGIN)
                    .unwrap_or(ordinary),
            )
        });
        let Some(mut pick) = pick else {
            break;
        };
        pick.explore = unheard(listener, snapshot.meta(pick.row).track_id);
        fresh_used |= pick.category == Category::Fresh;
        resurface_used |= pick.category == Category::Resurface;
        explored += usize::from(pick.explore);
        sequence.take(pick.row);
        picks.push(pick);
    }

    // Transition metadata may reorder the selected set, never change its members.
    // An opening discovery has cleared a stricter relevance floor. A late
    // exploratory slot must not be swapped into that position for tempo alone.
    let fixed = usize::from(moved || (due && picks.first().is_some_and(|pick| pick.explore)));
    // The request's predecessor is already accounted for in the selection
    // scores. Reward learned adjacencies inside the queue exactly once.
    let continuation = |from: usize, to: usize| {
        if from == previous { 0.0 } else { sequence_bonus(snapshot.meta(from).track_id, snapshot.meta(to).track_id) }
    };
    let mut previous = previous;
    if fixed > 0 {
        picks[0].features.transition =
            transition::smoothness(snapshot.meta(previous), snapshot.meta(picks[0].row)) as f32;
        previous = picks[0].row;
    }
    for chunk in picks[fixed..].chunks_mut(LOOKAHEAD_BATCH) {
        order_with_lookahead(snapshot, previous, chunk, continuation);
        if let Some(last) = chunk.last() {
            previous = last.row;
        }
    }

    RadioBatch { anchor: (!only_anchor).then_some(anchor), moved, picks }
}

fn rank_sections(snapshot: &Snapshot, anchor: usize, ranked: &mut [Candidate], load: &SectionLoader<'_>) {
    let size = ranked.len().min(POOL);
    let pool = &mut ranked[..size];
    let ids = std::iter::once(anchor)
        .chain(pool.iter().map(|candidate| candidate.row))
        .map(|row| snapshot.meta(row).track_id)
        .collect::<Vec<_>>();
    let sections = load(&ids);
    let dimension = snapshot.dimension();
    let parts = |row| {
        let values = sections.get(&snapshot.meta(row).track_id)?;
        if !(2 * dimension..=4 * dimension).contains(&values.len())
            || !values.len().is_multiple_of(dimension)
            || !values.iter().all(|value| value.is_finite())
        {
            return None;
        }
        Some(values.split_at(dimension))
    };
    let Some((intro, body)) = parts(anchor) else { return };
    let scores: Vec<_> = pool
        .iter()
        .map(|candidate| {
            parts(candidate.row).map_or(f32::NAN, |(other_intro, other_body)| {
                0.4 * dot(intro, other_intro)
                    + 0.3 * best_section_matches(body, other_body, dimension)
                    + 0.3 * best_section_matches(other_body, body, dimension)
            })
        })
        .collect();
    let ranks = calibration::relative_scores(&scores);
    for ((candidate, score), rank) in pool.iter_mut().zip(scores).zip(ranks) {
        if score.is_finite() {
            candidate.features.section_rank = Some(rank);
        }
    }
}

fn best_section_matches(from: &[f32], to: &[f32], dimension: usize) -> f32 {
    let total: f32 = from
        .chunks_exact(dimension)
        .map(|section| to.chunks_exact(dimension).map(|other| dot(section, other)).fold(-1.0, f32::max))
        .sum();
    #[expect(clippy::cast_precision_loss, reason = "there are at most three body vectors")]
    let count = (from.len() / dimension) as f32;
    total / count
}

fn unheard(listener: &Listener, track: Uuid) -> bool {
    listener.tracks.get(&track).is_none_or(|signal| !signal.familiar())
}

fn category(listener: &Listener, meta: &crate::snapshot::TrackMeta) -> Category {
    match listener.tracks.get(&meta.track_id) {
        Some(signal)
            if signal.near_completions >= 2 && signal.last_played.is_some_and(|last| listener.now - last >= MONTH) =>
        {
            Category::Resurface
        }
        Some(signal) if signal.familiar() => Category::Familiar,
        _ if (0..=MONTH).contains(&(listener.now - meta.added_at)) => Category::Fresh,
        _ => Category::Adjacent,
    }
}

fn discovery_due(session: &Session, listener: &Listener, request: &RadioRequest<'_>) -> bool {
    if session.radio_starts == 0 || session.skip_streak != 0 {
        return false;
    }
    // Both clients keep the next item across automatic tail refreshes. Do
    // not schedule another discovery immediately behind an unheard one.
    let protected = request.transition_from.filter(|id| Some(*id) != session.current);
    if protected.is_some_and(|id| unheard(listener, id)) {
        return false;
    }
    let interval = match request.focus {
        Focus::Closer => 7,
        Focus::Wider => 3,
        Focus::Balanced if session.successes >= 3 => 4,
        Focus::Balanced => 5,
    };
    session.familiar_run + usize::from(protected.is_some()) + 1 >= interval
}

struct Sequence<'a> {
    snapshot: &'a Snapshot,
    picked: Vec<usize>,
    taken: HashSet<usize>,
    artists: HashMap<Uuid, usize>,
    per_artist: usize,
}

impl<'a> Sequence<'a> {
    fn new(snapshot: &'a Snapshot, per_artist: usize) -> Self {
        Self { snapshot, picked: Vec::new(), taken: HashSet::new(), artists: HashMap::new(), per_artist }
    }

    fn allows(&self, row: usize) -> bool {
        !self.taken.contains(&row)
            && self
                .snapshot
                .meta(row)
                .credited_artists()
                .all(|artist| self.artists.get(&artist).copied().unwrap_or(0) < self.per_artist)
    }

    fn take(&mut self, row: usize) {
        self.taken.extend(self.snapshot.clones(row));
        for artist in self.snapshot.meta(row).credited_artists() {
            *self.artists.entry(artist).or_default() += 1;
        }
        self.picked.push(row);
    }

    fn best<'c>(
        &self,
        candidates: impl Iterator<Item = &'c Candidate>,
        weights: &Weights,
        model: Option<&crate::ranker::Model>,
    ) -> Option<RadioPick> {
        candidates
            .filter(|candidate| self.allows(candidate.row))
            .take(POOL)
            .map(|candidate| {
                let sameness = self
                    .picked
                    .iter()
                    .map(|&row| self.snapshot.affinity(row, candidate.row))
                    .fold(0.0_f32, f32::max)
                    .max(0.0);
                let section_bonus = candidate.features.section_rank.map_or(0.0, |rank| {
                    SECTION_WEIGHT * weights.similarity * f64::from((rank - 0.5) * candidate.features.weight)
                });
                let reference = candidate.base + section_bonus;
                let correction = model.map_or(0.0, |model| model.correction(candidate.features, reference));
                let score = reference - weights.sameness * f64::from(sameness) + correction;
                let features = Features { sameness, ..candidate.features };
                (candidate.row, score, features, candidate.category, reference)
            })
            // Preserve the earlier candidate on a tie, including across the pool cutoff.
            .reduce(|best, next| if next.1.total_cmp(&best.1).is_gt() { next } else { best })
            .map(|(row, score, features, category, reference)| {
                #[expect(clippy::cast_possible_truncation, reason = "a score")]
                let score = score as f32;
                RadioPick { row, explore: false, score, features, category, reference_score: reference as f32 }
            })
    }
}

fn order_with_lookahead(
    snapshot: &Snapshot,
    previous: usize,
    picks: &mut [RadioPick],
    continuation: impl Fn(usize, usize) -> f64,
) {
    let original = picks.to_vec();
    let count = picks.len();
    let pair = |from, to| {
        let overlap = snapshot.meta(from).artists.iter().any(|id| snapshot.meta(to).is_by(*id));
        0.8 * transition::smoothness(snapshot.meta(from), snapshot.meta(to))
            + 0.1 * (1.0 + f64::from(snapshot.between(from, to)).clamp(-1.0, 1.0))
            + continuation(from, to)
            - if overlap { ADJACENT_ARTIST_PENALTY } else { 0.0 }
    };
    let mut edges = [[0.0; LOOKAHEAD_BATCH]; LOOKAHEAD_BATCH + 1];
    for (index, from) in original.iter().map(|pick| pick.row).chain([previous]).enumerate() {
        for (target, to) in original.iter().enumerate() {
            edges[index][target] = pair(from, to.row);
        }
    }
    #[derive(Clone)]
    struct Path {
        indices: [u8; LOOKAHEAD_BATCH],
        used: u32,
        last: usize,
        score: f64,
    }
    let mut beam = vec![Path { indices: [0; LOOKAHEAD_BATCH], used: 0, last: count, score: 0.0 }];
    let mut next = Vec::with_capacity(6 * count);
    for (position, slot) in original.iter().enumerate() {
        next.clear();
        for path in &beam {
            for (index, pick) in original.iter().enumerate() {
                if pick.explore != slot.explore || (path.used & (1 << index)) != 0 {
                    continue;
                }
                let mut extended = path.clone();
                extended.indices[position] = index as u8;
                extended.used |= 1 << index;
                // Only the first new item may survive a refresh. Preserve
                // relevance there while optimising transitions in the tail.
                extended.score += edges[path.last][index];
                if position == 0 {
                    extended.score += 1.5 * f64::from(pick.reference_score);
                }
                extended.last = index;
                next.push(extended);
            }
        }
        next.sort_unstable_by(|a, b| b.score.total_cmp(&a.score).then(a.indices.cmp(&b.indices)));
        next.truncate(6);
        std::mem::swap(&mut beam, &mut next);
    }
    if let Some(best) = beam.first() {
        let mut from = previous;
        for (pick, index) in picks.iter_mut().zip(best.indices) {
            *pick = original[usize::from(index)];
            pick.features.transition = transition::smoothness(snapshot.meta(from), snapshot.meta(pick.row)) as f32;
            from = pick.row;
        }
    }
}

fn taste_anchor(
    snapshot: &Snapshot,
    centre: &[f32],
    excluded: &HashSet<usize>,
    rng: &mut Rng,
    skip: impl Fn(usize) -> bool,
) -> Option<usize> {
    let nearest = crate::snapshot::top_k(&snapshot.affinities(centre), ANCHOR_CANDIDATES, |row| {
        skip(row) || excluded.contains(&row)
    });
    let scores: Vec<f64> = nearest.iter().map(|hit| f64::from(hit.score)).collect();
    let best = scores.iter().copied().fold(f64::MIN, f64::max);
    let weights: Vec<f64> = scores.iter().map(|score| ((score - best) / ANCHOR_TEMPERATURE).exp()).collect();
    let mut threshold = rng.next_f64() * weights.iter().sum::<f64>();
    for (hit, weight) in nearest.iter().zip(&weights) {
        threshold -= weight;
        if threshold <= 0.0 {
            return Some(hit.row);
        }
    }
    nearest.first().map(|hit| hit.row)
}

fn stuck(snapshot: &Snapshot, seed: usize, tail: &[usize]) -> Option<Vec<Uuid>> {
    let artists = &snapshot.meta(seed).artists;
    let window = &tail[tail.len().saturating_sub(STUCK_WINDOW)..];
    let repeats = window.iter().filter(|&&row| snapshot.meta(row).artists.iter().any(|a| artists.contains(a))).count();
    (repeats >= STUCK_REPEATS).then(|| artists.clone())
}

fn other_mode(taste: &Taste, seed: &[f32], rng: &mut Rng) -> usize {
    let nearest = taste.nearest_mode(seed).unwrap_or(0);
    let others: Vec<usize> = (0..taste.modes.len()).filter(|&index| index != nearest).collect();
    if others.is_empty() {
        return nearest;
    }
    let total: f64 = others.iter().map(|&index| taste.modes[index].share).sum();
    let mut roll = rng.next_f64() * total;
    for &index in &others {
        roll -= taste.modes[index].share;
        if roll < 0.0 {
            return index;
        }
    }
    others[others.len() - 1]
}

fn pick_mode(taste: &Taste, rng: &mut Rng) -> usize {
    let mut roll = rng.next_f64();
    for (index, mode) in taste.modes.iter().enumerate() {
        roll -= mode.share;
        if roll < 0.0 {
            return index;
        }
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rules::Rules;
    use crate::snapshot::tests::meta;
    use crate::taste::{TrackSignal, taste};

    fn library() -> Snapshot {
        let mut rng = Rng::new(9);
        let rows = (0..60u32)
            .map(|i| {
                #[expect(clippy::cast_possible_truncation, reason = "test noise")]
                let v: Vec<f32> =
                    (0..6).map(|d| if d == i as usize % 3 { 1.0 } else { rng.next_f64() as f32 * 0.4 }).collect();
                (meta(u128::from(i), u128::from(i % 12), &format!("t{i}")), v)
            })
            .collect();
        Snapshot::new(6, rows)
    }

    fn listener(signals: &[(u128, f64)]) -> Listener {
        Listener {
            user: Uuid::from_u128(5),
            now: 1_000,
            day: 1,
            tracks: signals
                .iter()
                .map(|&(id, score)| (Uuid::from_u128(id), TrackSignal { score, plays: 1, ..TrackSignal::default() }))
                .collect(),
            rules: Rules::default(),
            sequences: Default::default(),
        }
    }

    #[test]
    fn sections_rerank_the_same_candidate_pool_and_missing_sections_fall_back() {
        let snapshot = Snapshot::new(
            2,
            vec![
                (meta(1, 1, "seed"), vec![1.0, 0.0]),
                (meta(2, 2, "a"), vec![1.0, 0.0]),
                (meta(3, 3, "b"), vec![1.0, 0.0]),
            ],
        );
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let request = request(Some(1), &[], 1, Focus::Balanced);
        let control = next(&snapshot, &listener, &taste, &request);
        assert_eq!(snapshot.meta(control.picks[0].row).track_id, Uuid::from_u128(2));
        let load = |ids: &[Uuid]| {
            assert_eq!(ids, &[Uuid::from_u128(1), Uuid::from_u128(2), Uuid::from_u128(3)]);
            HashMap::from([
                (ids[0], vec![1.0, 0.0, 0.0, 1.0]),
                (ids[1], vec![0.0, 1.0, 1.0, 0.0]),
                (ids[2], vec![1.0, 0.0, 0.0, 1.0]),
            ])
        };
        let request = RadioRequest { load_sections: Some(&load), ..request };
        let sections = next(&snapshot, &listener, &taste, &request);
        assert_eq!(snapshot.meta(sections.picks[0].row).track_id, Uuid::from_u128(3));
        assert_eq!(sections.picks[0].features.section_rank, Some(1.0));
    }

    #[test]
    fn section_loading_is_bounded_and_invalid_vectors_keep_the_original_ranking() {
        let rows = (1..=250_u128).map(|id| (meta(id, id, &format!("song{id}")), vec![1.0, 0.0])).collect();
        let snapshot = Snapshot::new(2, rows);
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let request = request(Some(1), &[], 6, Focus::Balanced);
        let expected = next(&snapshot, &listener, &taste, &request);
        let load = |ids: &[Uuid]| {
            assert_eq!(ids.len(), POOL + 1);
            assert_eq!(ids[0], Uuid::from_u128(1));
            HashMap::from([(ids[0], vec![1.0; 4]), (ids[1], vec![f32::NAN; 4]), (ids[2], vec![1.0; 5])])
        };
        let request = RadioRequest { load_sections: Some(&load), ..request };
        assert_eq!(next(&snapshot, &listener, &taste, &request), expected);
    }

    #[test]
    fn shared_featured_artists_respect_the_same_cap_and_duplicate_credits_count_once() {
        let rows = (0..=200u128)
            .map(|id| {
                let mut track = meta(id, id, &format!("t{id}"));
                if (1..=160).contains(&id) {
                    track.artists.extend([Uuid::from_u128(500), Uuid::from_u128(500)]);
                }
                (track, vec![1.0, 0.0])
            })
            .collect();
        let snapshot = Snapshot::new(2, rows);
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        for (limit, expected) in [(6, 1), (8, 2)] {
            let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], limit, Focus::Balanced));
            assert_eq!(batch.picks.len(), limit);
            assert_eq!(
                batch.picks.iter().filter(|p| snapshot.meta(p.row).is_by(Uuid::from_u128(500))).count(),
                expected
            );
        }
    }

    #[test]
    fn depleted_close_pool_does_not_fall_back_to_unrelated_tracks() {
        let mut rows = vec![(meta(0, 0, "seed"), vec![1.0, 0.0])];
        for id in 1..=4u32 {
            rows.push((meta(u128::from(id), 100, &format!("close{id}")), vec![1.0, id as f32 * 0.01]));
        }
        for id in 5..=34u128 {
            rows.push((meta(id, id, &format!("far{id}")), vec![0.0, 1.0]));
        }
        let snapshot = Snapshot::new(2, rows);
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], 5, Focus::Closer));
        assert_eq!(batch.picks.len(), 1, "artist limits should not force unrelated filler");
        assert!(batch.picks.iter().all(|p| p.row <= 4));
    }

    #[test]
    fn closer_expands_one_step_to_fill_from_the_next_neighborhood() {
        let rows = (0..=100u32)
            .map(|id| {
                let cosine = 1.0 - id as f32 / 101.0;
                let artist = if (1..=15).contains(&id) { 500 } else { u128::from(id) };
                (meta(u128::from(id), artist, &format!("t{id}")), vec![cosine, (1.0 - cosine * cosine).sqrt()])
            })
            .collect();
        let snapshot = Snapshot::new(2, rows);
        let listener = listener(&[]);
        let batch = next(&snapshot, &listener, &taste(&snapshot, &listener), &request(Some(0), &[], 6, Focus::Closer));
        assert_eq!(batch.picks.len(), 6);
        assert_eq!(batch.picks.iter().filter(|p| snapshot.meta(p.row).is_by(Uuid::from_u128(500))).count(), 1);
        assert!(batch.picks.iter().all(|p| p.features.similarity_rank.unwrap() >= 0.75));
        assert!(batch.picks.iter().any(|p| p.features.similarity_rank.unwrap() < 0.85));
    }

    #[test]
    fn transition_metadata_cannot_change_which_tracks_are_selected() {
        let make = |smooth: bool| {
            let rows = (0..=100u32)
                .map(|id| {
                    let cosine = 1.0 - id as f32 / 101.0;
                    let mut track = meta(u128::from(id), u128::from(id), &format!("t{id}"));
                    let matches_seed = id == 0 || (smooth && id == 2);
                    track.tempo_bpm = Some(if matches_seed { 120.0 } else { 150.0 });
                    track.musical_key = Some(if matches_seed { 0 } else { 6 });
                    (track, vec![cosine, (1.0 - cosine * cosine).sqrt()])
                })
                .collect();
            Snapshot::new(2, rows)
        };
        let listener = listener(&[]);
        let selected = |snapshot: &Snapshot, limit, focus| {
            next(snapshot, &listener, &taste(snapshot, &listener), &request(Some(0), &[], limit, focus))
                .picks
                .iter()
                .map(|p| p.row)
                .collect::<HashSet<_>>()
        };
        assert_eq!(selected(&make(false), 1, Focus::Closer), HashSet::from([1]));
        for focus in [Focus::Closer, Focus::Balanced, Focus::Wider] {
            for limit in [1, 6] {
                assert_eq!(
                    selected(&make(false), limit, focus),
                    selected(&make(true), limit, focus),
                    "a smooth but weaker match must not replace a sound match"
                );
            }
        }
    }

    #[test]
    fn compressed_cosines_do_not_let_transition_metadata_override_seed_evidence() {
        let mut seed = meta(0, 10, "seed");
        seed.tempo_bpm = Some(120.0);
        seed.musical_key = Some(0);
        let mut near = meta(1, 11, "near");
        near.tempo_bpm = Some(150.0);
        near.musical_key = Some(6);
        let mut farther = meta(2, 12, "farther");
        farther.tempo_bpm = Some(120.0);
        farther.musical_key = Some(0);
        let vector = |cosine: f32| vec![cosine, (1.0 - cosine * cosine).sqrt()];
        let snapshot = Snapshot::new(2, vec![(seed, vec![1.0, 0.0]), (near, vector(0.95)), (farther, vector(0.94))]);
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let request = request(Some(0), &[], 1, Focus::Closer);
        let after = next(&snapshot, &listener, &taste, &request);
        assert_eq!(after.picks[0].row, 1);
        assert!(after.picks[0].features.similarity > 0.94, "retain raw evidence for diagnostics");
    }

    #[test]
    fn a_seeded_radio_follows_the_seed_and_skips_the_queue() {
        let snapshot = library();
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let queue = [Uuid::from_u128(3)];
        let request = RadioRequest {
            seed: Some(Uuid::from_u128(0)),
            queue: &queue,
            recent: &[],
            session: None,
            limit: 10,
            focus: Focus::Balanced,
            ..RadioRequest::default()
        };
        let batch = next(&snapshot, &listener, &taste, &request);

        assert_eq!(batch.anchor, Some(0));
        assert_eq!(batch.picks.len(), 10);
        let rows: HashSet<usize> = batch.picks.iter().map(|p| p.row).collect();
        assert!(!rows.contains(&0) && !rows.contains(&3));
        let close = batch.picks.iter().filter(|p| p.row % 3 == 0).count();
        assert!(close >= 5, "{batch:?}");
    }

    #[test]
    fn playlist_radio_uses_the_shared_sound_and_excludes_members_and_blocked_tracks() {
        let snapshot = Snapshot::new(
            2,
            vec![
                (meta(0, 10, "left"), vec![1.0, 0.0]),
                (meta(1, 11, "right"), vec![0.0, 1.0]),
                (meta(2, 12, "balanced"), vec![1.0, 1.0]),
                (meta(3, 13, "near left"), vec![1.0, 0.05]),
                (meta(4, 14, "near right"), vec![0.05, 1.0]),
            ],
        );
        let mut listener = listener(&[]);
        let profile = taste(&snapshot, &listener);
        let members = [Uuid::from_u128(0), Uuid::from_u128(1)];
        let (multiple, count) =
            for_playlist(&snapshot, &listener, &profile, &request(None, &[], 1, Focus::Closer), &members);
        assert_eq!(count, 2);
        assert_eq!(multiple.picks[0].row, 2);
        let (single, count) =
            for_playlist(&snapshot, &listener, &profile, &request(None, &[], 1, Focus::Closer), &members[..1]);
        assert_eq!(count, 1);
        assert_eq!(single, next(&snapshot, &listener, &profile, &request(Some(0), &[], 1, Focus::Closer)));
        let (missing, count) =
            for_playlist(&snapshot, &listener, &profile, &request(None, &[], 1, Focus::Closer), &[Uuid::from_u128(42)]);
        assert_eq!(count, 0);
        assert!(missing.picks.is_empty());
        listener.rules = Rules::new([Uuid::from_u128(2)], []);
        let profile = taste(&snapshot, &listener);
        let (filtered, _) =
            for_playlist(&snapshot, &listener, &profile, &request(None, &[], 6, Focus::Closer), &members);
        assert!(!filtered.picks.is_empty());
        assert!(filtered.picks.iter().all(|pick| pick.row > 2));
    }

    #[test]
    fn personal_radio_reaches_the_last_eligible_recording_without_repeating_a_seed() {
        let mut copy = meta(2, 12, "copy");
        copy.content_hash = "hash1".into();
        let snapshot =
            Snapshot::new(1, vec![(meta(1, 11, "a"), vec![1.0]), (copy, vec![1.0]), (meta(3, 13, "b"), vec![1.0])]);
        let queue = [Uuid::from_u128(3)];
        for listener in [listener(&[]), listener(&[(1, 1.0)])] {
            let profile = taste(&snapshot, &listener);
            let batch = next(&snapshot, &listener, &profile, &request(None, &queue, 6, Focus::Balanced));
            assert_eq!(batch.picks.len(), 1);
            assert_ne!(batch.picks[0].row, 2);
            assert!(
                next(&snapshot, &listener, &profile, &request(Some(1), &queue, 6, Focus::Balanced)).picks.is_empty()
            );
        }
    }

    #[test]
    fn successive_personal_batches_exhaust_small_catalogs_without_recycling_copies() {
        let rows = (1..=8u128)
            .map(|id| {
                let mut track = meta(id, 100 + id, &format!("song{id}"));
                if id == 8 {
                    track.content_hash = "hash1".into();
                }
                (track, vec![1.0])
            })
            .collect();
        let snapshot = Snapshot::new(1, rows);
        let mut listener = listener(&[(6, -1.0)]);
        listener.rules = crate::rules::Rules::new([Uuid::from_u128(7)], []);
        let profile = taste(&snapshot, &listener);
        let mut excluded = Vec::new();
        let mut recordings = HashSet::new();
        for expected in [2, 2, 1, 0] {
            let batch = next(
                &snapshot,
                &listener,
                &profile,
                &RadioRequest {
                    transition_from: excluded.last().copied(),
                    ..request(None, &excluded, 2, Focus::Balanced)
                },
            );
            assert_eq!(batch.picks.len(), expected);
            for pick in batch.picks {
                let track = snapshot.meta(pick.row);
                assert!(recordings.insert(&track.content_hash));
                assert!(!matches!(track.track_id.as_u128(), 6 | 7));
                excluded.push(track.track_id);
            }
        }
    }

    #[test]
    fn changing_station_after_skips_respects_the_new_seed_and_single_song_playlists() {
        use crate::session::{Action, Event};
        let snapshot = library();
        let listener = listener(&[(1, 1.0)]);
        let profile = taste(&snapshot, &listener);
        let event = |id, action| Event {
            track: Uuid::from_u128(id),
            action,
            at: 999,
            listened: 5,
            duration: 180,
            chosen: false,
        };
        let session = Session::build(
            &snapshot,
            &[event(1, Action::Liked), event(4, Action::Skipped), event(7, Action::Started), event(7, Action::Skipped)],
            listener.now,
        );
        let new_station = RadioRequest { session: Some(&session), ..request(Some(2), &[], 3, Focus::Closer) };
        let (playlist, _) = for_playlist(&snapshot, &listener, &profile, &new_station, &[Uuid::from_u128(2)]);
        let track = next(&snapshot, &listener, &profile, &new_station);
        assert_eq!(track.anchor, Some(2));
        assert_eq!(playlist.anchor, Some(2));
        assert!(!track.picks.is_empty());
        assert!(track.picks.iter().all(|pick| pick.row != 2 && cluster(&snapshot, pick.row) == 2));
        let continuation = RadioRequest { seed: session.current, ..new_station };
        let resumed = next(&snapshot, &listener, &profile, &continuation);
        assert_eq!(resumed.anchor, Some(1));
        assert!(resumed.picks.iter().all(|pick| pick.row != 7));
    }

    #[test]
    fn tied_catalog_rotates_across_days_and_separates_artist_pairs() {
        let snapshot = Snapshot::new(
            1,
            (0..60u128).map(|id| (meta(id + 1, 100 + id / 2, &format!("song{id}")), vec![1.0])).collect(),
        );
        let mut unique = HashSet::new();
        let mut adjacent = 0;
        let mut total = 0;
        for day in 1..=14 {
            let listener = Listener { day, now: day * 86_400, ..listener(&[]) };
            let profile = taste(&snapshot, &listener);
            let request = request(None, &[], 12, Focus::Balanced);
            let batch = next(&snapshot, &listener, &profile, &request);
            assert_eq!(batch, next(&snapshot, &listener, &profile, &request));
            assert_eq!(batch.picks.len(), 12);
            unique.extend(batch.picks.iter().map(|pick| pick.row));
            for pair in batch.picks.windows(2) {
                total += 1;
                adjacent += usize::from(snapshot.meta(pair[0].row).artist() == snapshot.meta(pair[1].row).artist());
            }
        }
        eprintln!("equal scores: {} of 60 tracks, {adjacent} of {total} transitions repeat an artist", unique.len());
        assert!(unique.len() >= 45);
        assert_eq!(adjacent, 0);
    }

    #[test]
    fn without_a_seed_the_radio_starts_from_taste_or_anywhere() {
        let snapshot = library();
        for listener in [listener(&[]), listener(&[(1, 2.0), (4, 1.0)])] {
            let taste = taste(&snapshot, &listener);
            let request = RadioRequest { limit: 3, ..RadioRequest::default() };
            let batch = next(&snapshot, &listener, &taste, &request);
            assert!(batch.anchor.is_some());
            assert_eq!(batch.picks.len(), 3);
        }
    }

    #[test]
    fn a_stuck_radio_moves_to_another_artist() {
        let snapshot = library();
        let liked: Vec<(u128, f64)> = (0..30).map(|i| (i, 1.0)).collect();
        let listener = listener(&liked);
        let taste = taste(&snapshot, &listener);

        let queue = [Uuid::from_u128(12), Uuid::from_u128(24), Uuid::from_u128(36), Uuid::from_u128(0)];
        let request = RadioRequest {
            seed: Some(Uuid::from_u128(0)),
            queue: &queue,
            recent: &[],
            session: None,
            limit: 5,
            focus: Focus::Balanced,
            ..RadioRequest::default()
        };
        let batch = next(&snapshot, &listener, &taste, &request);
        assert!(batch.moved);
        let anchor = batch.anchor.unwrap_or_default();
        assert_ne!(snapshot.meta(anchor).artist(), Uuid::from_u128(0));
        assert_eq!(batch.picks[0].row, anchor);
    }

    fn request<'a>(seed: Option<u128>, queue: &'a [Uuid], limit: usize, focus: Focus) -> RadioRequest<'a> {
        RadioRequest { seed: seed.map(Uuid::from_u128), queue, limit, focus, ..RadioRequest::default() }
    }

    fn cluster(snapshot: &Snapshot, row: usize) -> usize {
        let vector = snapshot.vector(row);
        (0..3).max_by(|&a, &b| vector[a].total_cmp(&vector[b])).unwrap_or(0)
    }

    fn at(mut listener: Listener, now: i64) -> Listener {
        listener.now = now;
        listener
    }

    #[test]
    fn one_taste_keeps_the_radio_in_it() {
        let snapshot = library();
        let liked: Vec<(u128, f64)> = (0..60).filter(|i| i % 3 == 0).map(|i| (i, 1.0)).collect();
        let (mut inside, mut total) = (0, 0);
        for day in 0..10 {
            let listener = at(listener(&liked), 1_000 + day * 86_400);
            let taste = taste(&snapshot, &listener);
            let batch = next(&snapshot, &listener, &taste, &request(None, &[], 8, Focus::Balanced));
            for pick in batch.picks.iter().filter(|pick| !pick.explore) {
                total += 1;
                inside += usize::from(cluster(&snapshot, pick.row) == 0);
            }
        }
        assert!(total > 0 && inside * 10 >= total * 7, "{inside} of {total}");
    }

    #[test]
    fn two_tastes_are_both_visited() {
        let snapshot = library();
        let liked: Vec<(u128, f64)> = (0..60).filter(|i| i % 3 != 1).map(|i| (i, 1.0)).collect();
        let mut anchors = HashSet::new();
        for day in 0..20 {
            let listener = at(listener(&liked), 1_000 + day * 86_400);
            let taste = taste(&snapshot, &listener);
            let batch = next(&snapshot, &listener, &taste, &request(None, &[], 4, Focus::Balanced));
            anchors.extend(batch.anchor.map(|row| cluster(&snapshot, row)));
        }
        assert_eq!(anchors, HashSet::from([0, 2]));
    }

    #[test]
    fn closer_stays_with_the_seed_and_wider_strays() {
        let snapshot = library();
        let liked: Vec<(u128, f64)> = (0..60).filter(|i| i % 3 == 0).map(|i| (i, 1.0)).collect();
        let listener = listener(&liked);
        let taste = taste(&snapshot, &listener);
        let away = |focus: Focus| {
            let batch = next(&snapshot, &listener, &taste, &request(Some(1), &[], 12, focus));
            batch.picks.iter().filter(|pick| cluster(&snapshot, pick.row) != 1).count()
        };
        assert!(away(Focus::Closer) <= 4, "four artists, two tracks each, fill eight of twelve");
        assert!(away(Focus::Wider) > away(Focus::Closer));
    }

    #[test]
    fn blocked_artists_never_play_and_downranked_ones_rarely() {
        let snapshot = library();
        let mut listener = listener(&[]);
        let taste = taste(&snapshot, &listener);
        let seed_artist = snapshot.meta(0).artist();
        listener.rules = Rules::new([Uuid::from_u128(3)], [Uuid::from_u128(6)]);

        let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], 12, Focus::Balanced));
        assert!(batch.picks.iter().all(|pick| snapshot.meta(pick.row).artist() != Uuid::from_u128(3)));
        assert_ne!(seed_artist, Uuid::from_u128(3));
        assert!(
            batch
                .picks
                .iter()
                .all(|pick| snapshot.meta(pick.row).artist() != Uuid::from_u128(6) || pick.features.weight < 1.0)
        );
    }

    #[test]
    fn lookahead_can_choose_a_better_path_than_the_smoothest_first_pair() {
        let snapshot = Snapshot::new(
            2,
            [-10.0, -11.0, -7.0, -14.0]
                .into_iter()
                .enumerate()
                .map(|(index, loudness)| {
                    let mut track = meta(index as u128, index as u128, "track");
                    track.loudness_lufs = Some(loudness);
                    (track, vec![1.0, 0.0])
                })
                .collect(),
        );
        let picks = [1, 2, 3].map(|row| RadioPick {
            row,
            explore: false,
            score: 1.0,
            features: Features::default(),
            category: Category::Familiar,
            reference_score: 1.0,
        });
        assert!(
            transition::smoothness(snapshot.meta(0), snapshot.meta(1))
                > transition::smoothness(snapshot.meta(0), snapshot.meta(2))
        );
        let mut looked_ahead = picks;
        order_with_lookahead(&snapshot, 0, &mut looked_ahead, |_, _| 0.0);
        assert_eq!(looked_ahead.map(|pick| pick.row), [2, 1, 3]);
    }

    #[test]
    fn a_resurface_requires_two_finishes_and_a_full_month_away() {
        let now = 2 * MONTH;
        let mut listener = at(listener(&[]), now);
        let mut recent = meta(7, 2, "recent");
        recent.added_at = now - MONTH;
        assert_eq!(category(&listener, &recent), Category::Fresh);
        listener.tracks.insert(
            recent.track_id,
            TrackSignal { near_completions: 1, last_played: Some(now - MONTH), ..Default::default() },
        );
        assert_eq!(category(&listener, &recent), Category::Familiar);
        listener.tracks.get_mut(&recent.track_id).unwrap().near_completions = 2;
        assert_eq!(category(&listener, &recent), Category::Resurface);
        listener.tracks.get_mut(&recent.track_id).unwrap().last_played = Some(now - MONTH + 1);
        assert_eq!(category(&listener, &recent), Category::Familiar);
    }

    #[test]
    fn transition_ordering_keeps_the_selected_set_and_places_a_smooth_track_first() {
        let mut rows = Vec::new();
        for id in 0..3u128 {
            let mut track = meta(id, id, &format!("t{id}"));
            track.tempo_bpm = Some(if id == 1 { 150.0 } else { 120.0 });
            track.musical_key = Some(if id == 1 { 6 } else { 0 });
            rows.push((track, vec![1.0, 0.0]));
        }
        let snapshot = Snapshot::new(2, rows);
        let listener = listener(&[]);
        let taste = taste(&snapshot, &listener);

        let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], 2, Focus::Balanced));
        assert_eq!(batch.picks.iter().map(|p| p.row).collect::<Vec<_>>(), [2, 1]);
        assert!(batch.picks[0].features.transition > 0.9);
    }

    #[test]
    fn learned_pairs_order_the_tail_until_a_skip() {
        use crate::history::{Listen, Transitions};
        use crate::listening::{End, Grade};

        let snapshot = Snapshot::new(1, (1..=4).map(|id| (meta(id, id, "song"), vec![1.0])).collect());
        let mut listener = listener(&[(2, 1.0), (3, 1.0), (4, 1.0)]);
        let taste = taste(&snapshot, &listener);
        let mut request = request(Some(1), &[], 3, Focus::Balanced);
        request.transition_from = Some(Uuid::from_u128(1));
        let order = |listener: &Listener, request: &RadioRequest<'_>| {
            next(&snapshot, listener, &taste, request)
                .picks
                .iter()
                .map(|pick| snapshot.meta(pick.row).track_id.as_u128())
                .collect::<Vec<_>>()
        };
        assert_eq!(order(&listener, &request), [2, 3, 4]);
        let mut pairs = Transitions::default();
        for start in [-2_000, 0] {
            for (id, offset) in [(4, 0), (3, 200)] {
                let play = Listen {
                    track: Uuid::from_u128(id),
                    session: listener.user,
                    at: start + offset,
                    end: End::Completed,
                    seconds: 200,
                    duration: 200,
                    browsed: true,
                    radio: false,
                    same_period: false,
                };
                pairs.observe(play, Some(Grade::NearComplete), listener.now);
            }
        }
        listener.sequences = pairs.finish();
        assert_eq!(order(&listener, &request), [2, 4, 3]);
        let mut session = Session::default();
        session.skip_streak = 1;
        request.session = Some(&session);
        assert_eq!(order(&listener, &request), [2, 3, 4]);
    }

    #[test]
    fn ordering_avoids_a_shared_guest_with_the_previous_track() {
        let snapshot = Snapshot::new(
            1,
            (0..3u128)
                .map(|id| {
                    let mut track = meta(id, id, &format!("song{id}"));
                    if id < 2 {
                        track.artists.push(Uuid::from_u128(100));
                    }
                    (track, vec![1.0])
                })
                .collect(),
        );
        let mut picks = [1, 2].map(|row| RadioPick {
            row,
            explore: false,
            score: 1.0,
            features: Features::default(),
            category: Category::Familiar,
            reference_score: 1.0,
        });
        order_with_lookahead(&snapshot, 0, &mut picks, |_, _| 0.0);
        assert_eq!(picks.map(|pick| pick.row), [2, 1]);
    }

    #[test]
    fn transition_ordering_preserves_discovery_slots_and_selection_scores() {
        let snapshot = Snapshot::new(
            1,
            (0..4u128)
                .map(|id| {
                    let mut track = meta(id, id, &format!("t{id}"));
                    track.tempo_bpm = Some(if id == 1 { 150.0 } else { 120.0 });
                    track.musical_key = Some(if id == 1 { 6 } else { 0 });
                    (track, vec![1.0])
                })
                .collect(),
        );
        let mut picks = (1..4)
            .map(|row| RadioPick {
                row,
                explore: row == 2,
                score: row as f32,
                features: Features::default(),
                category: Category::Familiar,
                reference_score: row as f32,
            })
            .collect::<Vec<_>>();
        order_with_lookahead(&snapshot, 0, &mut picks, |_, _| 0.0);
        assert_eq!(picks.iter().map(|p| p.row).collect::<Vec<_>>(), [3, 2, 1]);
        assert_eq!(picks.iter().map(|p| p.explore).collect::<Vec<_>>(), [false, true, false]);
        assert!(picks.iter().all(|p| p.score == p.row as f32));
    }

    #[test]
    fn discoveries_are_unheard_and_still_fit_the_seed() {
        let snapshot = library();
        let listener = listener(&[(0, 2.0), (3, 1.0), (6, 1.0)]);
        let taste = taste(&snapshot, &listener);
        let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], 8, Focus::Balanced));
        let discoveries: Vec<_> = batch.picks.iter().filter(|pick| pick.explore).collect();
        assert!(!discoveries.is_empty());
        assert!(discoveries.iter().all(|pick| !listener.tracks.contains_key(&snapshot.meta(pick.row).track_id)));
        assert!(discoveries.iter().all(|pick| cluster(&snapshot, pick.row) == 0));
    }

    #[test]
    fn current_session_changes_the_ranking_of_a_listener_with_two_tastes() {
        use crate::session::{Action, Event};
        let snapshot = library();
        let listener = listener(&[(0, 1.0), (3, 1.0), (2, 1.0), (5, 1.0)]);
        let taste = taste(&snapshot, &listener);
        let feedback = |id, action, at| Event {
            track: Uuid::from_u128(id),
            action,
            at,
            listened: 10,
            duration: 200,
            chosen: false,
        };
        let session = Session::build(
            &snapshot,
            &[feedback(0, Action::Skipped, 995), feedback(3, Action::Skipped, 996), feedback(2, Action::Liked, 999)],
            listener.now,
        );
        let mut request = request(None, &[], 6, Focus::Balanced);
        request.session = Some(&session);
        let batch = next(&snapshot, &listener, &taste, &request);
        let close = batch.picks.iter().filter(|pick| cluster(&snapshot, pick.row) == 2).count();
        assert!(close >= 4, "{batch:?}");
    }

    #[test]
    fn recent_favourites_are_penalized_but_can_return_and_rules_still_win() {
        let snapshot =
            Snapshot::new(2, (0..4u128).map(|id| (meta(id, id + 20, &format!("t{id}")), vec![1.0, 0.0])).collect());
        let mut listener = listener(&[(0, 2.0), (3, 2.0)]);
        if let Some(signal) = listener.tracks.get_mut(&Uuid::from_u128(3)) {
            signal.last_played = Some(listener.now - 86_400);
        }
        assert!(listener.tracks[&Uuid::from_u128(3)].fatigue(listener.now) > 0.0);
        let taste = taste(&snapshot, &listener);
        let batch = next(&snapshot, &listener, &taste, &request(Some(0), &[], 20, Focus::Balanced));
        assert!(batch.picks.iter().any(|pick| snapshot.meta(pick.row).track_id == Uuid::from_u128(3)));
        listener.rules = Rules::new((0..12).map(Uuid::from_u128), []);
        let batch = next(&snapshot, &listener, &taste, &request(None, &[], 6, Focus::Balanced));
        assert!(batch.picks.is_empty());
    }

    #[test]
    fn discoveries_survive_continuous_queue_refreshes() {
        use crate::session::{Action, Event};
        let rows = (1..=100u128).map(|id| (meta(id, id, "song"), vec![1.0, 0.0])).collect();
        let snapshot = Snapshot::new(2, rows);
        let mut listener = at(listener(&(1..=60).map(|id| (id, 1.0)).collect::<Vec<_>>()), 10_000);
        let mut events = Vec::new();
        let mut queue = Vec::new();
        let mut discoveries = 0;
        // Simulate the web and Android clients: keep one upcoming item,
        // replace the rest after each reaction. No position after the first
        // in a refreshed batch will actually play.
        for _ in 0..28 {
            let session = Session::build(&snapshot, &events, listener.now);
            let ids: Vec<_> = queue.iter().map(|&(id, _)| id).collect();
            let request = RadioRequest {
                seed: session.current,
                limit: 6,
                queue: &ids,
                session: Some(&session),
                transition_from: ids.last().copied(),
                recent: &session.heard,
                ..Default::default()
            };
            let batch = next(&snapshot, &listener, &taste(&snapshot, &listener), &request);
            for pick in batch.picks {
                queue.push((snapshot.meta(pick.row).track_id, pick.explore));
            }
            let (track, discovery) = queue.remove(0);
            queue.truncate(1);
            if discovery {
                discoveries += 1;
                assert!(!queue[0].1, "do not stack discoveries");
            }
            let start = Event {
                track,
                action: Action::RadioStart(discovery),
                at: listener.now,
                listened: 0,
                duration: 80,
                chosen: false,
            };
            events.push(start);
            listener.now += 80;
            events.push(Event { action: Action::Completed, at: listener.now, listened: 80, ..start });
            listener.tracks.insert(
                track,
                TrackSignal { last_played: Some(listener.now), plays: 1, score: 1.0, ..Default::default() },
            );
        }
        assert!((5..=7).contains(&discoveries), "{discoveries} discoveries out of 28");
    }

    #[test]
    fn cadence_counts_starts_and_respects_skips_focus_and_protected_discovery() {
        use crate::session::{Action, Event};
        let snapshot = library();
        let listener = listener(&[(1, 1.0), (2, 1.0)]);
        let start = Event {
            track: Uuid::from_u128(1),
            action: Action::RadioStart(false),
            at: 990,
            listened: 0,
            duration: 200,
            chosen: false,
        };
        let mut events = vec![start; 3];
        let session = Session::build(&snapshot, &events, 1000);
        let mut request = request(Some(1), &[], 6, Focus::Balanced);
        assert!(!discovery_due(&session, &listener, &request));
        request.transition_from = Some(Uuid::from_u128(2));
        assert!(discovery_due(&session, &listener, &request));
        request.focus = Focus::Closer;
        assert!(!discovery_due(&session, &listener, &request));
        request.focus = Focus::Wider;
        request.transition_from = Some(Uuid::from_u128(3));
        assert!(!discovery_due(&session, &listener, &request));
        request.transition_from = None;
        events.push(Event { action: Action::Skipped, listened: 4, ..start });
        assert!(!discovery_due(&Session::build(&snapshot, &events, 1000), &listener, &request));
        events.push(Event { action: Action::RadioStart(true), ..start });
        let session = Session::build(&snapshot, &events, 1000);
        assert_eq!(session.familiar_run, 0);
        assert_eq!(session.radio_starts, 4);
    }

    #[test]
    fn a_successful_session_opens_more_discoveries_and_a_skip_streak_returns_to_familiar_music() {
        use crate::session::{Action, Event};
        let rows = (1..=30u128).map(|id| (meta(id, id, &format!("t{id}")), vec![1.0, 0.0])).collect();
        let snapshot = Snapshot::new(2, rows);
        let mut listener = listener(&(1..=15).map(|id| (id, 1.0)).collect::<Vec<_>>());
        for signal in listener.tracks.values_mut() {
            signal.last_played = Some(listener.now - 86_400);
        }
        let taste = taste(&snapshot, &listener);
        let event = |id, action| Event {
            track: Uuid::from_u128(id),
            action,
            at: 999,
            listened: 10,
            duration: 200,
            chosen: false,
        };
        let successful = Session::build(
            &snapshot,
            &[event(1, Action::Started), event(1, Action::Liked), event(2, Action::Liked), event(3, Action::Liked)],
            listener.now,
        );
        let misses = Session::build(
            &snapshot,
            &[
                event(1, Action::Started),
                event(1, Action::Skipped),
                event(2, Action::Skipped),
                event(3, Action::Skipped),
            ],
            listener.now,
        );
        let discoveries = |session| {
            let mut request = request(Some(1), &[], 6, Focus::Balanced);
            request.session = session;
            let batch = next(&snapshot, &listener, &taste, &request);
            assert!(
                batch
                    .picks
                    .iter()
                    .all(|pick| pick.explore == !listener.tracks.contains_key(&snapshot.meta(pick.row).track_id))
            );
            batch.picks.iter().filter(|pick| !listener.tracks.contains_key(&snapshot.meta(pick.row).track_id)).count()
        };
        assert_eq!(discoveries(None), 1);
        assert_eq!(discoveries(Some(&successful)), 2);
        assert_eq!(discoveries(Some(&misses)), 0);
    }
}
#[cfg(test)]
#[test]
#[ignore = "local comparison with a synthetic library"]
fn radio_pick_latency_budget() {
    use crate::snapshot::tests::meta;
    use std::hint::black_box;
    use std::time::Instant;

    const DIM: usize = 1024;
    for size in [2_000, 50_000] {
        let snapshot = Snapshot::new(
            DIM,
            (0..size)
                .map(|row| {
                    let dimensions = (0..DIM as u64)
                        .map(|column| {
                            let mixed = random::mix((row as u64) << 16 | column);
                            f32::from((mixed >> 48) as u16) / 32_768.0 - 1.0
                        })
                        .collect();
                    let mut metadata = meta(row as u128 + 1, row as u128 + 1, &format!("track {row}"));
                    metadata.tempo_bpm = Some(80.0 + (row % 100) as f32);
                    metadata.musical_key = Some((row % 24) as u8);
                    metadata.loudness_lufs = Some(-8.0 - (row % 14) as f32);
                    metadata.added_at = if row % 10 == 0 { MONTH * 2 - 86_400 } else { 0 };
                    (metadata, dimensions)
                })
                .collect(),
        );
        let profile = Listener { user: Uuid::from_u128(1), now: MONTH * 2, ..Listener::default() };
        let taste = taste::taste(&snapshot, &profile);
        let mut current = Vec::new();
        for iteration in 0..44 {
            let seed = Some(Uuid::from_u128((iteration + 1) as u128));
            let request = RadioRequest { seed, limit: 20, ..RadioRequest::default() };
            let start = Instant::now();
            black_box(next(&snapshot, &profile, &taste, &request));
            if iteration >= 4 {
                current.push(start.elapsed());
            }
        }
        current.sort_unstable();
        eprintln!("{size} tracks, p95: {:?}", current[37]);
    }
}
