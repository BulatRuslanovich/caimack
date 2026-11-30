// SPDX-License-Identifier: AGPL-3.0-only

use std::path::Path;

use anyhow::Context;
use lofty::config::{ParseOptions, WriteOptions};
use lofty::file::{AudioFile, FileType, TaggedFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey, ItemValue, Tag, TagItem, TagType};

#[derive(Debug, Clone, Default)]
pub struct AudioMetadata {
    pub title: Option<String>,
    pub artists: Vec<String>,
    pub album_artists: Vec<String>,
    pub compilation: bool,
    pub album: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub track_number: Option<i32>,
    pub disc_number: Option<i32>,
    pub duration_seconds: i32,
    pub cover: Option<Vec<u8>>,
    pub lyrics: Option<String>,
    pub codec: Option<&'static str>,
    pub bitrate_kbps: Option<i32>,
    pub sample_rate_hz: Option<i32>,
    pub bits_per_sample: Option<i32>,
}

pub fn read(path: &Path) -> Option<AudioMetadata> {
    let tagged = read_tagged(path, ParseOptions::default())?;
    let properties = tagged.properties();
    let codec = match tagged.file_type() {
        FileType::Mpeg => Some("mp3"),
        FileType::Flac => Some("flac"),
        _ => None,
    };

    #[expect(clippy::cast_possible_truncation, reason = "track lengths are far below i32::MAX seconds")]
    let duration_seconds = properties.duration().as_secs_f64().round_ties_even() as i32;
    let positive = |value: Option<u32>| value.filter(|&v| v > 0).and_then(|v| i32::try_from(v).ok());

    let mut metadata = AudioMetadata {
        duration_seconds,
        codec,
        bitrate_kbps: positive(properties.audio_bitrate()),
        sample_rate_hz: positive(properties.sample_rate()),
        bits_per_sample: positive(properties.bit_depth().map(u32::from)),
        ..AudioMetadata::default()
    };

    if let Some(tag) = tagged.primary_tag().or_else(|| tagged.first_tag()) {
        fill_from_tag(&mut metadata, tag);
    }
    Some(metadata)
}

#[derive(Default)]
pub struct AudiobookMetadata {
    pub duration_ms: i64,
    pub title: Option<String>,
    pub album: Option<String>,
    pub author: Option<String>,
    pub narrator: Option<String>,
    pub cover: Option<Vec<u8>>,
}

pub fn read_audiobook(path: &Path, with_cover: bool) -> Option<AudiobookMetadata> {
    let tagged = read_tagged(path, ParseOptions::new().read_cover_art(with_cover))?;
    let duration_ms = i64::try_from(tagged.properties().duration().as_millis()).ok()?;
    if duration_ms <= 0 {
        return None;
    }

    let mut metadata = AudiobookMetadata { duration_ms, ..AudiobookMetadata::default() };
    if let Some(tag) = tagged.primary_tag().or_else(|| tagged.first_tag()) {
        metadata.title = clean(tag.title().as_deref());
        metadata.album = book_tag(tag.album().as_deref(), "unknown album");
        metadata.author = book_tag(tag.get_string(ItemKey::AlbumArtist), "unknown artist")
            .or_else(|| book_tag(tag.artist().as_deref(), "unknown artist"));
        metadata.narrator = clean(tag.get_string(ItemKey::Performer));
        metadata.cover = with_cover.then(|| front_cover(tag)).flatten();
    }
    Some(metadata)
}

fn book_tag(value: Option<&str>, placeholder: &str) -> Option<String> {
    clean(value).filter(|name| {
        let lower = name.to_ascii_lowercase();
        lower != placeholder && !lower.strip_prefix(placeholder).is_some_and(|suffix| suffix.starts_with(" ("))
    })
}

fn read_tagged(path: &Path, options: ParseOptions) -> Option<TaggedFile> {
    let opened = Probe::open(path).map_err(|error| error.to_string());
    let guessed = opened.and_then(|probe| probe.guess_file_type().map_err(|error| error.to_string()));
    match guessed.and_then(|probe| probe.options(options).read().map_err(|error| error.to_string())) {
        Ok(tagged) => Some(tagged),
        Err(error) => {
            tracing::debug!("No readable audio in {}: {error}", path.display());
            None
        }
    }
}

fn fill_from_tag(metadata: &mut AudioMetadata, tag: &Tag) {
    metadata.title = clean(tag.title().as_deref());
    metadata.artists = clean_all(tag.get_strings(ItemKey::TrackArtist));
    metadata.album_artists = clean_all(tag.get_strings(ItemKey::AlbumArtist));
    metadata.compilation = tag.get_string(ItemKey::FlagCompilation).is_some_and(|value| {
        let value = value.trim();
        value == "1" || value.eq_ignore_ascii_case("true")
    });
    metadata.album = clean(tag.album().as_deref());
    metadata.genre = clean(tag.genre().as_deref());
    metadata.year = year(tag);
    metadata.track_number = tag.track().filter(|&n| n > 0).and_then(|n| i32::try_from(n).ok());
    metadata.disc_number = tag.disk().filter(|&n| n > 0).and_then(|n| i32::try_from(n).ok());
    metadata.lyrics = clean(tag.get_string(ItemKey::UnsyncLyrics)).or_else(|| clean(tag.get_string(ItemKey::Lyrics)));

    metadata.cover = front_cover(tag);
}

fn front_cover(tag: &Tag) -> Option<Vec<u8>> {
    let pictures = tag.pictures();
    let cover = pictures.iter().find(|p| p.pic_type() == PictureType::CoverFront).or_else(|| pictures.first());
    cover.map(|p| p.data().to_vec()).filter(|data| !data.is_empty())
}

fn year(tag: &Tag) -> Option<i32> {
    let year = tag.date().map(|date| i32::from(date.year)).or_else(|| {
        let text = tag.get_string(ItemKey::Year).or_else(|| tag.get_string(ItemKey::RecordingDate))?;
        text.trim().get(..4)?.parse().ok()
    })?;
    (1..3000).contains(&year).then_some(year)
}

fn clean(value: Option<&str>) -> Option<String> {
    let cleaned = value?.replace('\0', "");
    let cleaned = cleaned.trim();
    (!cleaned.is_empty()).then(|| cleaned.to_owned())
}

fn clean_all<'a>(values: impl Iterator<Item = &'a str>) -> Vec<String> {
    values.filter_map(|value| clean(Some(value))).collect()
}

#[derive(Debug, Clone, Default)]
pub struct AudioTags {
    pub title: String,
    pub artists: Vec<String>,
    pub album_artists: Vec<String>,
    pub album: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub track_number: Option<i32>,
    pub disc_number: Option<i32>,
    pub cover: Option<Vec<u8>>,
    pub lyrics: Option<String>,
}

pub fn write(path: &Path, tags: &AudioTags) -> anyhow::Result<()> {
    let mut tagged = Probe::open(path)?.guess_file_type()?.read().context("Not a readable audio file")?;
    let tag_type = tagged.primary_tag_type();
    if tagged.tag(tag_type).is_none() {
        tagged.insert_tag(Tag::new(tag_type));
    }
    let tag = tagged.tag_mut(tag_type).context("The file cannot hold tags")?;

    tag.set_title(tags.title.clone());
    for (key, values) in [(ItemKey::TrackArtist, &tags.artists), (ItemKey::AlbumArtist, &tags.album_artists)] {
        tag.remove_key(key);
        for value in values {
            tag.push(TagItem::new(key, ItemValue::Text(value.clone())));
        }
    }
    match &tags.album {
        Some(album) => tag.set_album(album.clone()),
        None => tag.remove_album(),
    }
    match &tags.genre {
        Some(genre) => tag.set_genre(genre.clone()),
        None => tag.remove_genre(),
    }
    match tags.year.filter(|&year| year > 0) {
        Some(year) => {
            tag.insert_text(ItemKey::RecordingDate, year.to_string());
        }
        None => tag.remove_key(ItemKey::RecordingDate),
    }
    match tags.track_number.and_then(|n| u32::try_from(n).ok()).filter(|&n| n > 0) {
        Some(number) => tag.set_track(number),
        None => tag.remove_track(),
    }
    match tags.disc_number.and_then(|n| u32::try_from(n).ok()).filter(|&n| n > 0) {
        Some(number) => tag.set_disk(number),
        None => tag.remove_disk(),
    }
    if let Some(cover) = tags.cover.as_ref().filter(|cover| !cover.is_empty()) {
        let mime = if cover.starts_with(&[0x89, 0x50, 0x4E, 0x47]) { MimeType::Png } else { MimeType::Jpeg };
        tag.remove_picture_type(PictureType::CoverFront);
        tag.push_picture(Picture::unchecked(cover.clone()).pic_type(PictureType::CoverFront).mime_type(mime).build());
    }
    if let Some(lyrics) = tags.lyrics.as_ref().filter(|text| !text.trim().is_empty()) {
        let key = if tag_type == TagType::Id3v2 { ItemKey::UnsyncLyrics } else { ItemKey::Lyrics };
        tag.remove_key(ItemKey::Lyrics);
        tag.remove_key(ItemKey::UnsyncLyrics);
        tag.insert_text(key, lyrics.clone());
    }

    tagged.save_to_path(path, WriteOptions::default()).context("Could not write the tags")?;
    Ok(())
}

/// Replace front artwork only; retain other tags and the encoded audio frames.
pub fn write_front_cover(path: &Path, jpeg: &[u8]) -> anyhow::Result<bool> {
    let mut tagged = Probe::open(path)?.guess_file_type()?.read()?;
    let tag_type = tagged.primary_tag_type();
    if tagged.tag(tag_type).is_none() {
        tagged.insert_tag(Tag::new(tag_type));
    }
    let tag = tagged.tag_mut(tag_type).context("The file cannot hold artwork")?;
    let fronts: Vec<_> = tag.pictures().iter().filter(|p| p.pic_type() == PictureType::CoverFront).collect();
    if fronts.len() == 1 && fronts[0].data() == jpeg {
        return Ok(false);
    }
    tag.remove_picture_type(PictureType::CoverFront);
    tag.push_picture(
        Picture::unchecked(jpeg.to_vec()).pic_type(PictureType::CoverFront).mime_type(MimeType::Jpeg).build(),
    );
    tagged.save_to_path(path, WriteOptions::default())?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blank_values_are_dropped() {
        assert_eq!(clean(Some(" \0 ")), None);
    }

    #[test]
    fn values_are_trimmed() {
        assert_eq!(clean(Some("  Aurora Lane ")), Some("Aurora Lane".to_owned()));
    }

    #[test]
    fn compilation_is_preserved_without_fabricating_artist_tags() {
        let mut tag = Tag::new(TagType::Id3v2);
        tag.insert_text(ItemKey::FlagCompilation, "1".to_owned());
        tag.set_artist("Example Performer".to_owned());
        let mut metadata = AudioMetadata::default();
        fill_from_tag(&mut metadata, &tag);
        assert!(metadata.compilation);
        assert!(metadata.album_artists.is_empty());
        assert_eq!(metadata.artists, ["Example Performer"]);
    }

    #[test]
    fn compilation_preserves_explicit_album_artist() {
        let mut tag = Tag::new(TagType::VorbisComments);
        tag.insert_text(ItemKey::FlagCompilation, "true".to_owned());
        tag.insert_text(ItemKey::AlbumArtist, "Example Ensemble".to_owned());
        let mut metadata = AudioMetadata::default();
        fill_from_tag(&mut metadata, &tag);
        assert!(metadata.compilation);
        assert_eq!(metadata.album_artists, ["Example Ensemble"]);
    }

    #[test]
    fn false_or_missing_compilation_does_not_create_shared_credit() {
        for flag in [None, Some("0"), Some("false")] {
            let mut tag = Tag::new(TagType::Id3v2);
            if let Some(flag) = flag {
                tag.insert_text(ItemKey::FlagCompilation, flag.to_owned());
            }
            let mut metadata = AudioMetadata::default();
            fill_from_tag(&mut metadata, &tag);
            assert!(!metadata.compilation);
            assert!(metadata.album_artists.is_empty());
        }
    }
}
