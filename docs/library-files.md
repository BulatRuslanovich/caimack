# Music files and metadata on disk

Caimack reads MP3 and FLAC files from a read-only mount by default. Uploads
go to separate writable storage. If you want Caimack to rename files or
save artwork and lyrics alongside them, [back up your originals](operations.md#back-up-before-updating)
before you [enable file changes](#enable-file-changes).

## Matching recordings and FLAC upgrades

The scanner and ordinary uploads keep files with different SHA-256 hashes
as separate tracks, even when artist, title and duration match. An exact
file duplicate does not create another track.

Choosing **Replace with FLAC** keeps the track ID. The server checks the
selected ID and file hash again before replacing the audio. Files in the
mounted library stay in place. The server moves a replaced managed original
to `MUSIC_STORAGE_PATH/.track-backups/<track UUID>/<operation UUID>/`.
If the move fails, check the server log for the original path. To recover
the recording as a separate track, upload the saved file again. Backups
use disk space until an administrator removes them.

## Retry a failed scan

After a read or import failure, the scanner retries the file on the first
scheduled scan at least five minutes later. A change in size or modification
time makes it eligible sooner. Start a scan from **Upload** to retry
immediately, including when periodic scans are disabled. Files removed from
the catalog stay excluded at their original paths.

If a file changes to an exact copy of another track, the scan reports a
conflict. The affected track keeps its ID, playlist entries and catalog
edits. Playback and downloads pause for that track until the scanner can
verify the file. Restore the original or put a distinct recording at that
path and scan again. The server refreshes duration and audio properties
without overwriting edited titles, artists or albums.

## Enable file changes

Set `RENAME_MUSIC_FILES=true` for names derived from catalog artist and title,
or `EXPORT_MUSIC_METADATA=true` to save artwork and lyrics. In Compose, set
`MUSIC_LIBRARY_ACCESS=rw` for changes to source music. The backend user needs
write access to the parent directories. Recreate the API using the server
manager or your Compose file list. For a native backend set the flags in
`backend/.env` and restart. See [configuration](configuration.md).

At startup and after each scheduled or manual scan, the server checks all
eligible tracks in batches. This includes checking for external changes to
artwork and lyric companions. The interval before the next scheduled scan
starts when the previous scan finishes. With `LIBRARY_SCAN_INTERVAL_MINUTES=0`,
start a manual scan to pick up external changes after startup.

When either option is enabled, a background pass runs about every 30 seconds
between scans. It recovers unfinished file operations and processes queued
uploads, catalog edits and retries. PostgreSQL keeps at most one pending
revision per track. An edit made during processing stays queued for the next
pass. Check the **Upload** page for changes and errors, and the server log
for the number of tracks checked. Disabling an option stops new work for
that option. Journaled operations can still be recovered before a scan.

## Rename from catalog metadata

Names use the primary artist and title in the existing directory, as in
`Artist - Title.flac`. Embedded tags or accepted catalog edits qualify.
Name guesses from the original filename and external enrichment alone do
not qualify. Conflicts receive stable numeric suffixes without overwriting
another file. Same-stem lyric and image companions move together, including
language suffixes. Shared cover files stay in place. Ambiguous companions
shared across formats cause the rename to be skipped.

The database journal links old and new paths. Renames reserve destination
names with hard links before updating the catalog and removing old entries.
The filesystem must support hard links. The audio and identity remain intact.
Paths outside the library root are excluded.

## Export artwork and lyrics

Artwork is stored as a JPEG front cover in the MP3 or FLAC tags. Lyrics are
written beside the audio as UTF-8 `.lrc` for timed text or `.txt` for plain
text. Shared stems across audio formats are skipped. The export can replace
an existing companion at the target path after backing it up. It removes an
obsolete companion only if it still matches an earlier export.

Tag changes update the full file hash without re-encoding audio. Caimack
preserves the track ID, analysis, recommendations and stream cache for
app-managed changes. The export journal records source paths and hashes for
recovery. Replaced files are retained under
`MUSIC_STORAGE_PATH/.metadata-backups/<operation UUID>/` until an administrator
removes them. Include these files in your [backup](operations.md#back-up-before-updating)
while you need their original versions.
