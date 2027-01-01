# Listening stats

Open **Settings → Listening stats** on the web or Android to see your most
played songs, top artists and daily listening time. Only you can see your
account's stats. Weekly reports work with recommendations disabled.

## Read the weekly overview

The overview shows listening minutes, your most-played songs and artists,
distinct counts, and leading artist and decade cards. Open a tile for its
ranking or daily chart. Rankings compare with the previous full calendar week
and show how many available weeks an item spent in the top five. Refresh the
current week from its main overview.

Weeks run Monday through Sunday in your account's time zone.
`GET /api/me/listening-stats` returns the current week and 24 preceding weeks
from retained playback events, in newest-first order. Playback events are
retained for 180 days. The app omits weeks with no activity from the past-weeks
list.

## How time and rankings are counted

Listening time is derived from the increases in each playback attempt's cumulative
`listenedSeconds`, including progress checkpoints. Heartbeats, completion events,
pause checkpoints and retried reports are not summed independently. Playback
starts delimit repeat attempts on the same device/session. Separate devices have
separate counters. Seeking and pauses add no listening time. Completed and skipped
attempts both retain the time actually heard. The play threshold is the lower
of 30 seconds and the track duration minus one second, with a minimum of one
second. Time is assigned to the day of the progress report, so the reporting
interval can shift a small amount of time around midnight. Offline activity
appears after sync.

Songs rank by counted plays, with listening time breaking ties. Artists rank by
listening time, with plays breaking ties. Each credited artist receives the full listening time. For a duet, the
same minutes count for both artists. Adding their times can exceed your total. Decade cards use catalog years and the share of total listening
time, including music whose year is unknown in the denominator. Cards are omitted
when the required metadata or ranking is unavailable.

## Year in music

Open **Year in music** from Home in December or January. December shows the
current year and January shows the previous one, based on your account's time
zone. The story uses retained listening history and appears when you have
qualifying plays for that year. It works with recommendations disabled.

Use the arrows or swipe to move through the story. In the last chapter, you
can save a PNG of your highlights and open your top songs playlist. On Android,
the image goes to **Pictures → Caimack**. Your yearly playlists stay on Home
after the story ends in January.
