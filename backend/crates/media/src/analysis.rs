// SPDX-License-Identifier: AGPL-3.0-only

use std::fs::File;
use std::path::Path;

use anyhow::{Context, bail};
use symphonia::core::codecs::audio::AudioDecoderOptions;
use symphonia::core::errors::Error as DecodeError;
use symphonia::core::formats::probe::Hint;
use symphonia::core::formats::{FormatOptions, TrackType};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;

use crate::cues::{self, CueDetector, TrackCuePoints};
use crate::fingerprint::{self, FingerprintBuilder};
use crate::key::{self, KeyDetector, MusicalKey};
use crate::loudness::{Loudness, LoudnessMeter};
use crate::mert;
use crate::resample::Resampler;

#[derive(Default)]
pub struct Analysis {
    pub cues: Option<TrackCuePoints>,

    pub loudness: Option<Loudness>,
    pub key: Option<MusicalKey>,
    pub fingerprint: Option<Vec<u32>>,
}

struct WindowSink<'a> {
    emit: &'a mut dyn FnMut(Vec<f32>) -> bool,
    samples: Vec<f32>,
}

impl WindowSink<'_> {
    fn push(&mut self, mut chunk: &[f32]) -> bool {
        while !chunk.is_empty() {
            let take = chunk.len().min(mert::WINDOW_SAMPLES - self.samples.len());
            let (head, tail) = chunk.split_at(take);
            self.samples.extend_from_slice(head);
            chunk = tail;
            if self.samples.len() == mert::WINDOW_SAMPLES {
                let ready = std::mem::replace(&mut self.samples, Vec::with_capacity(mert::WINDOW_SAMPLES));
                if !(self.emit)(ready) {
                    return false;
                }
            }
        }
        true
    }
}

pub fn analyze(path: &Path, emit: Option<&mut dyn FnMut(Vec<f32>) -> bool>) -> anyhow::Result<Analysis> {
    analyze_cancelable(path, emit, || false)
}

pub fn analyze_cancelable(
    path: &Path,
    emit: Option<&mut dyn FnMut(Vec<f32>) -> bool>,
    cancelled: impl Fn() -> bool,
) -> anyhow::Result<Analysis> {
    let file = File::open(path).with_context(|| format!("Could not open {}", path.display()))?;
    analyze_file(file, path, emit, cancelled)
}

/// Use the same decoder, downmix and resampler as the library analysis.
/// Chromaprint only consumes the first two minutes of audio.
pub fn fingerprint_only(path: &Path) -> anyhow::Result<Option<Vec<u32>>> {
    let file = File::open(path).with_context(|| format!("Could not open {}", path.display()))?;
    let mut fingerprint = FingerprintBuilder::default();
    decode(file, path, None, Some(&mut fingerprint), None, || false)?;
    Ok(fingerprint.complete())
}

#[derive(Default)]
struct Detectors {
    cues: CueDetector,
    key: KeyDetector,
    loudness: LoudnessMeter,
}

pub fn analyze_file(
    file: File,
    path: &Path,
    emit: Option<&mut dyn FnMut(Vec<f32>) -> bool>,
    cancelled: impl Fn() -> bool,
) -> anyhow::Result<Analysis> {
    let mut detectors = Detectors::default();
    let mut fingerprint = FingerprintBuilder::default();
    decode(file, path, Some(&mut detectors), Some(&mut fingerprint), emit, cancelled)?;
    Ok(Analysis {
        cues: detectors.cues.complete(),
        loudness: detectors.loudness.complete(),
        key: detectors.key.complete(),
        fingerprint: fingerprint.complete(),
    })
}

/// Backfill an embedding without running the CPU detectors or Chromaprint again.
pub fn embedding_windows(
    file: File,
    path: &Path,
    emit: &mut dyn FnMut(Vec<f32>) -> bool,
    cancelled: impl Fn() -> bool,
) -> anyhow::Result<()> {
    decode(file, path, None, None, Some(emit), cancelled)
}

fn decode(
    file: File,
    path: &Path,
    mut detectors: Option<&mut Detectors>,
    mut fingerprint: Option<&mut FingerprintBuilder>,
    emit: Option<&mut dyn FnMut(Vec<f32>) -> bool>,
    cancelled: impl Fn() -> bool,
) -> anyhow::Result<()> {
    const _: () = assert!(key::SAMPLE_RATE == cues::SAMPLE_RATE && fingerprint::SAMPLE_RATE == cues::SAMPLE_RATE);

    let stream = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(extension) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(extension);
    }

    let mut format = symphonia::default::get_probe()
        .probe(&hint, stream, FormatOptions::default(), MetadataOptions::default())
        .context("Not a readable audio file")?;
    let track = format.default_track(TrackType::Audio).context("No audio track")?;
    let track_id = track.id;
    let params = track.codec_params.as_ref().and_then(|params| params.audio()).context("No audio codec parameters")?;
    let mut decoder = symphonia::default::get_codecs()
        .make_audio_decoder(params, &AudioDecoderOptions::default())
        .context("Unsupported audio codec")?;

    let mut windows = emit.map(|emit| WindowSink { emit, samples: Vec::with_capacity(mert::WINDOW_SAMPLES) });

    let mut to_cues = None;
    let mut to_mert = None;
    let mut interleaved: Vec<f32> = Vec::new();
    let mut mono: Vec<f32> = Vec::new();
    let mut for_cues: Vec<f32> = Vec::new();
    let mut for_mert: Vec<f32> = Vec::new();

    loop {
        anyhow::ensure!(!cancelled(), "Audio analysis cancelled");
        let packet = match format.next_packet() {
            Ok(Some(packet)) => packet,
            Ok(None) => break,
            Err(DecodeError::ResetRequired) => bail!("The stream changed its parameters midway"),
            Err(error) => return Err(error).context("Could not read the audio stream"),
        };
        if packet.track_id != track_id {
            continue;
        }

        let decoded = match decoder.decode(&packet) {
            Ok(decoded) => decoded,
            Err(DecodeError::DecodeError(_)) => continue,
            Err(error) => return Err(error).context("Could not decode the audio stream"),
        };
        let channels = decoded.spec().channels().count().max(1);
        let rate = decoded.spec().rate();
        decoded.copy_to_vec_interleaved(&mut interleaved);
        if let Some(full) = &mut detectors {
            full.loudness.feed(&interleaved, channels, rate);
        }

        mono.clear();
        mono.extend(interleaved.chunks_exact(channels).map(downmix));

        if let Some(fp) = &mut fingerprint {
            for_cues.clear();
            to_cues.get_or_insert_with(|| Resampler::new(rate, cues::SAMPLE_RATE)).process(&mono, &mut for_cues);
            fp.feed(&for_cues);
            if let Some(full) = &mut detectors {
                full.cues.feed(&for_cues);
                full.key.feed(&for_cues);
            } else if fp.is_full() {
                return Ok(());
            }
        }

        if let Some(sink) = windows.as_mut() {
            let to_mert = to_mert.get_or_insert_with(|| Resampler::new(rate, mert::SAMPLE_RATE));
            for_mert.clear();
            to_mert.process(&mono, &mut for_mert);
            if !sink.push(&for_mert) {
                if detectors.is_none() {
                    return Ok(());
                }
                windows = None;
            }
        }
    }

    anyhow::ensure!(to_cues.is_some() || to_mert.is_some(), "The file holds no decodable audio");
    if let (Some(mut resampler), Some(fp)) = (to_cues, fingerprint) {
        for_cues.clear();
        resampler.finish(&mut for_cues);
        if let Some(full) = detectors {
            full.cues.feed(&for_cues);
            full.key.feed(&for_cues);
        }
        fp.feed(&for_cues);
    }

    if let (Some(mut to_mert), Some(mut sink)) = (to_mert, windows) {
        for_mert.clear();
        to_mert.finish(&mut for_mert);
        if sink.push(&for_mert) && !sink.samples.is_empty() {
            (sink.emit)(sink.samples);
        }
    }

    Ok(())
}

fn downmix(frame: &[f32]) -> f32 {
    match frame {
        [mono] => *mono,
        [left, right] => (left + right) * std::f32::consts::FRAC_1_SQRT_2,
        many => many.iter().sum::<f32>() / many.len() as f32,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn arbitrary_decoder_chunks_cover_all_samples_in_order() {
        let width = mert::WINDOW_SAMPLES;
        let expected = [vec![1.0; width], vec![2.0; width], vec![3.0; 19]].concat();
        let mut windows = Vec::new();
        let mut emit = |window| {
            windows.push(window);
            true
        };
        let mut sink = WindowSink { emit: &mut emit, samples: Vec::new() };
        for chunk in expected.chunks(1234) {
            assert!(sink.push(chunk));
        }
        (sink.emit)(sink.samples);
        assert_eq!(windows.iter().map(Vec::len).collect::<Vec<_>>(), [width, width, 19]);
        assert_eq!(windows.concat(), expected);
    }
}
