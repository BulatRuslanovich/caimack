[Documentation](README.md#listen-on-your-devices)

# Listening stats

Open **Settings → Listening stats** in the web or Android client to see what
you played in Caimack. The weekly overview is available with recommendations
disabled.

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
separate counters. Seeking and pauses add no listening time; completed and skipped
attempts both retain the time actually heard. The play threshold is the lower
of 30 seconds and the track duration minus one second, with a minimum of one
second. Time is assigned to the day of the progress report, so the reporting
interval can shift a small amount of time around midnight. Offline activity
appears after sync.

Songs rank by counted plays, with listening time breaking ties. Artists rank by
listening time, with plays breaking ties. A credited artist receives the track's
listening time; therefore different artists' times must not be added to obtain
the user's total. Decade cards use catalog years and the share of total listening
time, including music whose year is unknown in the denominator. Cards are omitted
when the required metadata or ranking is unavailable.

These statistics are private to the account.

## Open your monthly recap

With [recommendations enabled](mert.md), open your recap from Home during the
first seven days of the month. It covers the previous month in your account's
time zone and appears when you have qualifying plays.

On the web and Android, use the arrows or swipe on a touchscreen to move through
the stories. From the last chapter, you can play your top tracks and save a PNG
of your highlights. Android saves it to **Pictures → Caimack** and can send it
through the system share sheet.
