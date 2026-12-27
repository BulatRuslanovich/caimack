# App settings

Choose a streaming quality on your phone and your computer picks it up too.
Adjust the equalizer and only that phone changes. With Connect, commands
such as enabling smart transitions apply to the player you are controlling.

Use the tables to check which settings travel with your account and what
each device remembers. For Docker and server options, see
[configuration](configuration.md).

## Account and server

| Owner and storage | Default | Effect |
| --- | --- | --- |
| Account · `user_settings.quality` | Normal | Low requests 64 kbps, Normal 128 kbps and Original the uploaded file. Applies to streaming and new individual downloads. Full library sync copies originals. |
| Account · `user_settings.time_zone` | UTC | Web and Desktop send the device time zone at sign-in. Listening reports use it to group plays into days. |
| Account · `user_settings.disable_auto_transfer` | False | Web and Desktop can resume locally when a selected Connect player disappears. Enable the restriction to require an explicit transfer. |
| Account · `taste_rules` | Empty | Personal preferences influence recommendations. |
| Server admin · `server_experiments.audiobooks` | Off | Controls audiobook availability across clients. |
| Server operator · environment and Compose | [Configuration reference](configuration.md) | Controls recommendation processing, import providers, upload limits, storage, network access and deployment. |

`PUT /api/me/settings` accepts a partial update and returns the complete saved
record. Clients send only the fields they changed. Two writes to the same field
use the last committed value. The next successful read picks up changes from
another device. Android writes only quality.

Desktop and Android try the server before reading account settings from an
offline library. On connection failure they can use the last confirmed response
cached for that server and user, then the library snapshot if available.
Settings changes require a server response and are never queued as library edits.

## Web and Desktop player

Each browser profile and Desktop installation has its own storage. The table
uses localStorage keys with the `music-streaming.` prefix unless stated otherwise.

| Key | Default | Effect |
| --- | --- | --- |
| Cookie `ms_locale` | Browser language, then English | Interface language |
| `theme`, `colorway`, `cover-tone` | Dark, Espresso (`coffee`), on | Brightness, accent palette and cover-derived colors |
| `new-year-mode`, `winter` (Web) | Automatic, cozy | Seasonal mode and decoration level. Garland, snow, vinyl and drifts start enabled. |
| `library-view`, `library-density` | Grid, comfortable | Layout and spacing of the library |
| `track-details` | Neither option selected | Show audio format and/or tempo and key |
| `player-effects` | Off, intensity 65, sensitivity 65 | Effect and response to music |
| `visualizer`, `lean-back-auto` | Both on | Visualization and automatic entry into the idle player |
| `remaining`, `queue-pinned` | Both off | Show remaining time and keep the queue open |
| `map-layers` | No hidden layers | Choose which layers appear on the library map |
| `auto-quality` | On | Allow the player to reduce quality during buffering |
| `equalizer` | Off, flat, 0 dB preamp, automatic headroom on | Adjust frequency bands and reduce clipping |
| `caimack.musicSources.disabled` (full key) | Empty | Exclude providers from the default import selection |
| `caimack.musicSources.externalSearch`, `caimack.musicSources.playlistImport` (full keys) | Both on | Search available providers and import playlist links |
| `yandexMusic.token` | Absent | Authorize Yandex Music. The VK integration uses a separate connection. |

IndexedDB stores the following preferences by account in the `sessions` store
of `caimack-player`. They survive player restarts on the same device.

| Fields | Default | Effect |
| --- | --- | --- |
| `volume`, `muted` | 100%, off | Local output level and mute |
| `shuffle`, `repeat` | Both off | Queue order and repetition |
| `crossfade`, `smartTransitions` | 0 seconds, on | Manual overlap and track-aware transitions |
| `normalizeVolume`, `autoplay` | Off, on | Level playback volume and continue with radio after the queue ends |

## Adjusting the equalizer

Select a band and press **−** or **+** to adjust it in 0.5 dB steps. Tap the value between the buttons to reset just that band. You can also drag a point. The bands and preamp range from −12 to +12 dB.

The line shows gain before the preamp. Web and Desktop account for overlapping filters, so the line can pass above or below the controls. Android shows the native EQ intervals. Automatic headroom lowers the preamp based on the peak of the curve. Extra headroom ranges from 0 to 3 dB and defaults to zero. The clipping warning estimates risk from your settings. It cannot detect distortion in a recording.

During local playback you can view the spectrum before or after processing. Android estimates the output from decoded audio and EQ settings without using the microphone. Reduced motion hides the spectrum.

## Desktop application

The local database stores connection and tray behavior for the installation.
Each server and account pair has a separate download profile.

| Key | Default | Effect |
| --- | --- | --- |
| `connection.server`, `connection.allowHttp` | Unset, off | Server address and permission to use local HTTP |
| `keepInTray` | Off | Keep running when the window closes |
| Profile `automatic` | Off | Download favorites and daily picks while full sync is disabled |
| Profile `sync.folder`, `enabled`, `paused` | Unset, off, off | Choose the library folder, start syncing or pause it |
| Profile `sync.remote`, `manual` | Both off | Permit remote HTTPS transfers or require manual synchronization |

## Android

Android stores the server address in DataStore and device preferences in the
named SharedPreferences files below. The saved queue belongs to the account
that created it.

| Storage and keys | Default | Effect |
| --- | --- | --- |
| DataStore `caimack.server`, `connection.allow_local_http` | Unset, off | Server address and permission to connect over local HTTP |
| `appearance` · theme, colorway, language | System, Espresso, system | Brightness, palette and interface language |
| `appearance` · new_year_mode, cover_tone, player_effects | Automatic, on, on | Seasonal style, cover-derived colors and playback effects |
| `appearance` · library_grid, library_density | List, comfortable | Library layout and spacing |
| `playback` · smart_transitions, normalize_volume | On, off | Track-aware transitions and volume leveling |
| `equalizer` · enabled, gains, preamp, auto_headroom, reserve_db | Off, flat, 0 dB, on, 0 dB | Frequency response and headroom |
| `haptics` · touch, music | On, off | Touch feedback and music vibration on supported devices |
| Saved queue · shuffle, repeat | Both off | Restore order and repetition with the queue |
| `radio.autoplay` | On | Continue with radio after the queue ends |
| `playback` · recap_reminder | Off | Monthly recap notification, subject to OS permission |
| `playback` · auto_download, favorite_limit | Off, 100 | Download daily picks and a limited number of favorites. Zero includes all favorites. |
| `library-sync` · enabled, paused | Both off | Full library sync takes over automatic downloads while active |
| `library-sync` · remote, metered, roaming | Off, blocked, off | Restrict transfers for the selected server and account |

The sleep timer, open lyrics panel and current radio seed are playback state.
Lyrics timing comes from track data. Android manages notification permission
and Quick Settings tiles. Session revocation, invitations, update checks and
manual imports are actions.
