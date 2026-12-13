// SPDX-License-Identifier: AGPL-3.0-only

use std::fs::File;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use anyhow::Context;
use tokio::io::AsyncReadExt;
use tokio::process::Command;
use tokio_util::sync::CancellationToken;

pub const EXECUTABLE: &str = "ffmpeg";

pub const HLS_INDEX: &str = "index.m3u8";
pub const HLS_MEDIA: &str = "media.m4s";
const HLS_SEGMENT_SECONDS: &str = "4";

fn command() -> Command {
    let mut command = Command::new(EXECUTABLE);
    command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::piped()).kill_on_drop(true);
    command
}

pub async fn is_present() -> bool {
    match command().arg("-version").output().await {
        Ok(output) => output.status.success(),
        Err(error) => {
            tracing::error!(%error, executable = EXECUTABLE, "Cannot start ffmpeg; check that it is installed on PATH");
            false
        }
    }
}

pub struct PartialHls(PathBuf);

impl Drop for PartialHls {
    fn drop(&mut self) {
        if !self.0.as_os_str().is_empty() {
            let path = std::mem::take(&mut self.0);
            crate::cleanup::defer(move || crate::cleanup::remove_dir(&path));
        }
    }
}

/// Remove partial renditions left by a previous process, before starting workers.
pub fn cleanup_partial_hls(root: &Path) -> std::io::Result<()> {
    for hash in std::fs::read_dir(root)? {
        let hash = hash?;
        if !hash.file_type()?.is_dir() {
            continue;
        }
        for entry in std::fs::read_dir(hash.path())? {
            let entry = entry?;
            let name = entry.file_name();
            let Some(stem) = name.to_str().and_then(|name| name.strip_suffix(".part")) else { continue };
            let Some((quality, id)) = stem.split_once('.') else { continue };
            if matches!(quality, "low" | "normal") && uuid::Uuid::parse_str(id).is_ok() && entry.file_type()?.is_dir() {
                std::fs::remove_dir_all(entry.path())?;
            }
        }
    }
    Ok(())
}

pub enum HlsOutcome {
    Ready(PartialHls),
    Cancelled,
    TimedOut,
    Failed,
}

impl PartialHls {
    async fn discard(mut self) {
        let path = std::mem::take(&mut self.0);
        crate::cleanup::run(move || crate::cleanup::remove_dir(&path)).await;
    }

    /// The caller verifies the source version before making the rendition visible.
    pub async fn publish(mut self, target: &Path) -> anyhow::Result<()> {
        if tokio::fs::try_exists(target).await? {
            tokio::fs::remove_dir_all(target)
                .await
                .with_context(|| format!("Could not replace {}", target.display()))?;
        }
        tokio::fs::rename(&self.0, target)
            .await
            .with_context(|| format!("Could not move HLS into {}", target.display()))?;
        self.0.clear();
        Ok(())
    }
}

fn hls_timeout(duration_seconds: i32) -> Duration {
    let seconds = u64::try_from(duration_seconds).unwrap_or_default();
    Duration::from_secs((30 + seconds * 2).clamp(60, 30 * 60))
}

const STDERR_LIMIT: usize = 8 * 1024;

async fn read_tail(mut pipe: impl tokio::io::AsyncRead + Unpin, tail: &mut Vec<u8>) -> std::io::Result<()> {
    let mut buffer = [0; STDERR_LIMIT];
    loop {
        let n = pipe.read(&mut buffer).await?;
        if n == 0 {
            return Ok(());
        }
        tail.drain(..(tail.len() + n).saturating_sub(STDERR_LIMIT));
        tail.extend_from_slice(&buffer[..n]);
    }
}

pub async fn prepare_hls(
    source: File,
    target: &Path,
    bitrate_kbps: u32,
    duration_seconds: i32,
    cancel: &CancellationToken,
) -> anyhow::Result<HlsOutcome> {
    run_hls(command(), source, target, bitrate_kbps, hls_timeout(duration_seconds), cancel).await
}

async fn run_hls(
    mut command: Command,
    source: File,
    target: &Path,
    bitrate_kbps: u32,
    timeout: Duration,
    cancel: &CancellationToken,
) -> anyhow::Result<HlsOutcome> {
    if cancel.is_cancelled() {
        return Ok(HlsOutcome::Cancelled);
    }
    let path = target.with_extension(format!("{}.part", uuid::Uuid::now_v7().simple()));
    let partial = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
        std::fs::create_dir_all(&path).with_context(|| format!("Could not create {}", path.display()))?;
        Ok(PartialHls(path))
    })
    .await??;

    // Pass the already-open MP3/FLAC as stdin. Reopening its name can pick up a replacement.
    let mut child = command
        .stdin(Stdio::from(source))
        .args(["-nostdin", "-hide_banner", "-loglevel", "error", "-i", "pipe:0"])
        .args(["-vn", "-map_metadata", "-1", "-map", "0:a:0", "-threads", "1", "-c:a", "aac", "-profile:a", "aac_low"])
        .args(["-b:a", &format!("{bitrate_kbps}k"), "-ac", "2", "-ar", "48000", "-f", "hls"])
        .args(["-hls_time", HLS_SEGMENT_SECONDS, "-hls_playlist_type", "vod", "-hls_segment_type", "fmp4"])
        .args(["-hls_flags", "independent_segments+single_file", "-hls_segment_filename"])
        .arg(partial.0.join(HLS_MEDIA))
        .arg("-y")
        .arg(partial.0.join(HLS_INDEX))
        .spawn()
        .context("ffmpeg could not be started")?;

    let mut stderr = Vec::with_capacity(STDERR_LIMIT);
    let pipe = child.stderr.take().context("Missing ffmpeg stderr pipe")?;
    let status = tokio::select! {
        biased;
        () = cancel.cancelled() => {
            child.kill().await.context("Could not stop ffmpeg")?;
            partial.discard().await;
            return Ok(HlsOutcome::Cancelled);
        }
        () = tokio::time::sleep(timeout) => {
            child.kill().await.context("Could not stop timed-out ffmpeg")?;
            tracing::warn!(timeout_secs = timeout.as_secs(), bitrate_kbps,
                stderr = String::from_utf8_lossy(&stderr).trim(), "HLS transcoding timed out");
            partial.discard().await;
            return Ok(HlsOutcome::TimedOut);
        }
        result = async { tokio::try_join!(child.wait(), read_tail(pipe, &mut stderr)) } => result?.0,
    };
    if !status.success() || !is_file(&partial.0.join(HLS_INDEX)).await? || !is_file(&partial.0.join(HLS_MEDIA)).await? {
        tracing::warn!(exit_status = %status, bitrate_kbps,
            stderr = String::from_utf8_lossy(&stderr).trim(), "ffmpeg failed to prepare HLS rendition");
        partial.discard().await;
        return Ok(HlsOutcome::Failed);
    }
    Ok(HlsOutcome::Ready(partial))
}

async fn is_file(path: &Path) -> std::io::Result<bool> {
    match tokio::fs::metadata(path).await {
        Ok(meta) => Ok(meta.is_file()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

pub async fn remux_flac(source: &Path, target: &Path) -> anyhow::Result<bool> {
    let output = command()
        .args(["-nostdin", "-hide_banner", "-loglevel", "error", "-i"])
        .arg(source)
        .args(["-map", "0:a:0", "-c:a", "copy", "-f", "flac", "-y"])
        .arg(target)
        .output()
        .await
        .context("ffmpeg could not be started")?;
    if output.status.success() && is_file(target).await? {
        return Ok(true);
    }
    tracing::warn!(
        file = %source.display(), exit_status = %output.status,
        stderr = String::from_utf8_lossy(&output.stderr).trim(),
        "ffmpeg failed to unpack FLAC audio"
    );
    Ok(false)
}

pub async fn convert_uploaded_audio_to_mp3(source: &Path, target: &Path) -> anyhow::Result<bool> {
    const OUTPUT_LIMIT: u64 = 64 * 1024 * 1024;
    let output_size = OUTPUT_LIMIT.to_string();
    // Use a seekable local input for formats whose index can be at the end.
    // Restrict demuxers and disable network protocols for imported audio.
    let mut child = command()
        .stderr(Stdio::null())
        .args([
            "-nostdin",
            "-hide_banner",
            "-max_alloc",
            "67108864",
            "-protocol_whitelist",
            "file,pipe",
            "-format_whitelist",
            "aac,mpegts,mov,mp3,flac,ogg,matroska,wav,aiff",
            "-threads",
            "1",
            "-i",
        ])
        .arg(source)
        .args([
            "-map",
            "0:a:0",
            "-map_metadata",
            "-1",
            "-vn",
            "-fs",
            &output_size,
            "-threads",
            "1",
            "-c:a",
            "libmp3lame",
            "-q:a",
            "0",
            "-f",
            "mp3",
        ])
        .arg(target)
        .spawn()
        .context("ffmpeg could not be started")?;
    match tokio::time::timeout(std::time::Duration::from_secs(60), child.wait()).await {
        Ok(status) => {
            if !status?.success() {
                return Ok(false);
            }
            let size = tokio::fs::metadata(target).await?.len();
            Ok(size > 0 && size < OUTPUT_LIMIT)
        }
        Err(_) => {
            child.kill().await.context("Could not stop ffmpeg")?;
            Ok(false)
        }
    }
}

pub async fn verify_import_audio(path: &Path) -> anyhow::Result<bool> {
    let mut verify = command();
    verify
        .stderr(Stdio::null())
        .args([
            "-nostdin",
            "-hide_banner",
            "-loglevel",
            "error",
            "-xerror",
            "-max_alloc",
            "67108864",
            "-protocol_whitelist",
            "file,pipe",
            "-format_whitelist",
            "mp3,flac",
            "-i",
        ])
        .arg(path)
        .args(["-map", "0:a:0", "-vn", "-f", "null", "-"]);
    match tokio::time::timeout(std::time::Duration::from_secs(55), verify.status()).await {
        Ok(status) => Ok(status?.success()),
        Err(_) => Ok(false),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hls_deadline_scales_with_the_track_and_has_hard_bounds() {
        assert_eq!(hls_timeout(-1), Duration::from_secs(60));
        assert_eq!(hls_timeout(180), Duration::from_secs(390));
        assert_eq!(hls_timeout(i32::MAX), Duration::from_secs(1800));
    }

    #[tokio::test]
    async fn stderr_is_drained_but_only_its_tail_is_kept() -> anyhow::Result<()> {
        let mut data = vec![b'x'; 10 * STDERR_LIMIT];
        data.extend_from_slice(b"last message");
        let mut tail = Vec::new();
        read_tail(data.as_slice(), &mut tail).await?;
        assert_eq!(tail.as_slice(), &data[data.len() - STDERR_LIMIT..]);
        Ok(())
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn stalled_encoder_is_reaped_on_timeout_or_cancellation() -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-stall-{}", uuid::Uuid::now_v7()));
        std::fs::create_dir_all(&root)?;
        let source = root.join("source");
        std::fs::write(&source, b"fixture")?;
        let target = root.join("low");
        for interrupt in [false, true] {
            let mut stub = Command::new("sh");
            stub.current_dir(&root)
                .args(["-c", "echo $$ > started; exec sleep 30"])
                .stderr(Stdio::piped())
                .kill_on_drop(true);
            let cancel = CancellationToken::new();
            let deadline = if interrupt { Duration::from_secs(10) } else { Duration::from_millis(500) };
            let work = run_hls(stub, File::open(&source)?, &target, 64, deadline, &cancel);
            let marker = root.join("started");
            let interrupt_task = async {
                if interrupt {
                    while !marker.exists() {
                        tokio::time::sleep(Duration::from_millis(10)).await;
                    }
                    cancel.cancel();
                }
            };
            let (result, ()) =
                tokio::time::timeout(Duration::from_secs(3), async { tokio::join!(work, interrupt_task) }).await?;
            assert!(matches!((interrupt, result?), (true, HlsOutcome::Cancelled) | (false, HlsOutcome::TimedOut)));
            assert!(!target.exists());
            #[cfg(target_os = "linux")]
            assert!(!Path::new("/proc").join(std::fs::read_to_string(&marker)?.trim()).exists());
            std::fs::remove_file(marker)?;
            assert_eq!(std::fs::read_dir(&root)?.count(), 1);
        }
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[tokio::test]
    async fn converts_aac_files_with_a_trailing_index() -> anyhow::Result<()> {
        if !is_present().await {
            return Ok(());
        }
        let directory = PartialHls(std::env::temp_dir().join(format!("caimack-ffmpeg-{}", uuid::Uuid::now_v7())));
        tokio::fs::create_dir(&directory.0).await?;
        let input = directory.0.join("indexed.m4a");
        let output = directory.0.join("normalized.mp3");
        let fixture = command()
            .args(["-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=220:duration=1", "-c:a", "aac"])
            .arg(&input)
            .output()
            .await?;
        anyhow::ensure!(fixture.status.success(), "could not generate AAC fixture");
        assert!(convert_uploaded_audio_to_mp3(&input, &output).await?);
        assert!(verify_import_audio(&output).await?);
        Ok(())
    }

    #[tokio::test]
    async fn converts_uploaded_transport_stream_to_mp3() -> anyhow::Result<()> {
        if !is_present().await {
            return Ok(());
        }
        let scratch = PartialHls(std::env::temp_dir().join(format!("caimack-ffmpeg-{}", uuid::Uuid::now_v7())));
        tokio::fs::create_dir(&scratch.0).await?;
        let source = scratch.0.join("source");
        let target = scratch.0.join("track.mp3");
        let generated = command()
            .args(["-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-c:a", "aac", "-f", "mpegts"])
            .arg(&source)
            .output()
            .await?;
        assert!(generated.status.success(), "{}", String::from_utf8_lossy(&generated.stderr));
        assert!(convert_uploaded_audio_to_mp3(&source, &target).await?);
        assert_eq!(crate::tags::read(&target).and_then(|tags| tags.codec), Some("mp3"));
        Ok(())
    }

    #[tokio::test]
    async fn aborting_a_future_removes_its_partial_rendition() -> anyhow::Result<()> {
        let path = std::env::temp_dir().join(format!("caimack-partial-{}", uuid::Uuid::now_v7()));
        std::fs::create_dir_all(&path)?;
        std::fs::write(path.join(HLS_MEDIA), b"partial")?;
        let (started, ready) = tokio::sync::oneshot::channel();
        let partial = PartialHls(path.clone());
        let task = tokio::spawn(async move {
            let _partial = partial;
            let _ = started.send(());
            std::future::pending::<()>().await;
        });
        ready.await?;
        task.abort();
        assert!(task.await.is_err());
        tokio::time::timeout(Duration::from_secs(3), async {
            while path.exists() {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await?;
        Ok(())
    }

    #[test]
    fn startup_cleanup_preserves_ready_variants_and_unrelated_directories() -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-hls-startup-{}", uuid::Uuid::now_v7()));
        let hash = root.join("hash");
        let stale = hash.join(format!("low.{}.part", uuid::Uuid::now_v7().simple()));
        let ready = hash.join("normal");
        let unrelated = hash.join("low.not-a-uuid.part");
        for path in [&stale, &ready, &unrelated] {
            std::fs::create_dir_all(path)?;
            std::fs::write(path.join(HLS_MEDIA), b"media")?;
        }
        cleanup_partial_hls(&root)?;
        assert!(!stale.exists());
        assert!(ready.join(HLS_MEDIA).exists());
        assert!(unrelated.join(HLS_MEDIA).exists());
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[tokio::test]
    async fn cancelled_and_failed_transcodes_leave_no_partial_files_or_damage_to_ready_audio() -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-hls-cancel-{}", uuid::Uuid::now_v7()));
        std::fs::create_dir_all(&root)?;
        let source = root.join("source.wav");
        let output = command()
            .args([
                "-nostdin",
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "anullsrc=r=48000:cl=stereo",
                "-t",
                "1",
                "-y",
            ])
            .arg(&source)
            .output()
            .await?;
        assert!(output.status.success());
        let target = root.join("low");
        let cancel = CancellationToken::new();
        let HlsOutcome::Ready(prepared) = prepare_hls(File::open(&source)?, &target, 64, 1, &cancel).await? else {
            anyhow::bail!("Expected a complete rendition");
        };
        assert!(!target.exists());
        prepared.publish(&target).await?;
        let original = std::fs::read(target.join(HLS_INDEX))?;
        cancel.cancel();
        assert!(matches!(prepare_hls(File::open(&source)?, &target, 64, 1, &cancel).await?, HlsOutcome::Cancelled));
        std::fs::write(&source, b"not audio")?;
        assert!(matches!(
            prepare_hls(File::open(&source)?, &target, 64, 1, &CancellationToken::new()).await?,
            HlsOutcome::Failed
        ));
        assert_eq!(std::fs::read(target.join(HLS_INDEX))?, original);
        assert_eq!(std::fs::read_dir(&root)?.count(), 2, "only the source and ready rendition remain");
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
