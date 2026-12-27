# Library map

Start with a track you know and listen to its neighbours. Each star on
your server’s map represents one track from your own collection.

1. **Enable audio analysis.** The server administrator needs the [MERT module](mert.md)
   and a supported NVIDIA or AMD GPU. Run this in the deployment directory.

        ./caimack.sh recommendations on

2. **Reload the web app and open Map.** Stars appear as the server finishes
   analysing tracks. You can start exploring while other songs are still in the queue.
3. **Select a star.** Play the track or choose **Radio from here** to hear songs
   with a similar sound.

![The web app’s 3D map with a selected track](screenshots/landing/moonlight/map-en.webp)

## Read the map

Tracks that sound alike appear close together in the web library's 3D galaxy.
The colours group nearby songs on the 3D
audio map. A star near the centre of each group shines as a landmark.
More plays also make a star brighter.
Hover to see a title or click or tap a star to open its track panel. The
panel stays in place as the view moves and offers playback and radio actions.

## Explore the galaxy

- Drag to pan. To rotate around a selected star, choose Rotate, drag with the
  right mouse button or hold Shift while dragging.
- Zoom with the wheel, a two-finger pinch or `+` and `-`. Drag with two fingers
  to pan. Double-click or double-tap a star to fly to it. You can also use
  Focus in the track panel or press `F` with the map focused.
- At close range, enable **Covers** to see artwork for up to six nearby
  tracks in 3D. Select a cover to open its track panel. Tracks without
  artwork remain selectable as stars.
- Use the back arrow to return to the previous view or `0` to fit the whole
  galaxy. The overview fits the current window even after a screen rotation.
  The toolbar also offers fullscreen and a shortcut to the current track.
- With the map focused, hold `W`/`S` to fly forward or back, `A`/`D` to move
  sideways and `Q`/`E` to move down or up. The arrow keys pan and Shift with
  the arrow keys rotates.

## Follow music

Select **Follow music** in 3D to centre the camera on the current track
and follow the player as tracks change. If the queue is empty or the
track is missing from the map, the camera waits for a mapped track or
a map update. Following never starts playback or changes the queue.

Select the button again or move the camera manually to stop following.
With animation off or reduced motion enabled, the camera still centres
each new track without transitions, inertia or pulsing.

## Layers and selection

Highlight a genre from the toolbar. Use the Layers menu to show or hide the
queue route, covers, constellation links, nebulae and animation in either
projection. Nebulae include a faint dust background. The queue layer
also controls the light trail when following music in 3D.
When stars overlap, the one closest to the pointer wins, with depth breaking
ties in 3D. The lasso holds the camera still and selects every visible star
whose projected centre falls inside the outline. The playback path uses
distances in the active projection and keeps up to 300 tracks closest to the
selection centre.

Use the projection button to switch between the galaxy and the Canvas 2D map.
The browser also switches to 2D if WebGL 2 is unavailable or the context is
lost. The desktop app opens the Canvas 2D map.

![Canvas 2D library map showing clusters of tracks and the area selection control](screenshots/landing/map.webp)

## If the map is missing or empty

- **No Map in the sidebar** — check that recommendations are enabled and reload the web app.
- **Empty library** — check your music folder and start a scan under **Upload**.
- **Still analysing tracks** — check the progress count. If it stops moving, [check the worker](mert.md).
- **Map updating** — keep listening on the previous map. Fit the whole map again to see new stars.

## Which tracks appear

The map needs the [recommendations module](mert.md) and MERT audio embeddings
computed on the server. It includes successful embeddings that match the
current model, window strategy, dimension, and audio hash. The mapped count
can be lower than the library count while analysis is still running.

`GET /api/library/map?projection=3d` projects the audio-neighbour graph into
three dimensions and includes an `x`, `y` and `z` for each track. PCA initializes
all three axes from the embeddings and the graph optimizer works in 3D.
The web client uses bisecting k-means on these three coordinates to assign
up to nine colours. It needs no additional API request or raw audio vectors.
The closest track to each region's centre becomes its landmark.

`GET /api/library/map` or `?projection=2d` returns the existing 2D response with
`x` and `y`. Both responses report `totalTracks` and `updating`, and each
projection has its own React Query entry. Opening the page requests the
selected projection. Hovering over the navigation link does not start a
server build. Leaving the page releases the map's cover tiles and stops
client refreshes. The server can finish a shared layout already in progress.

## Saved coordinates

Migration `0017_library_map.sql` adds a PostgreSQL cache shared by API instances.
It stores full-precision coordinates, track IDs and SHA-256 fingerprints of the
normalized audio vectors. Each projection has its own versioned cache key
for the current model and window strategy. Change `LAYOUT_VERSION_2D` or
`LAYOUT_VERSION_3D` in `recommendations/map/persistence.rs` when changing that
projection's semantics or saved representation.

The first request after an API restart restores the saved map. An identical set
of track IDs and vectors reuses its coordinates without optimization or a cache
write. Changes to titles, genres, popularity or listening history do not move
points. An index that has not loaded yet never overwrites the saved map.

## Rebuild rules

- Removing tracks preserves every surviving coordinate, even in a tiny library.
- If at least 80% of the current tracks have saved coordinates for the same
  audio vectors, they are fixed anchors. New or changed tracks are initialized
  near their saved audio neighbours and optimized for 80 epochs. Anchors retain
  their exact coordinates across the rebuild.
- With fewer than 80% unchanged anchors, the projection starts afresh from PCA
  with a fixed seed and stable index ordering, using 400 epochs (200 above
  10,000 tracks). Maps with one to three tracks use PCA alone in 3D and
  evenly spaced positions in 2D.
- Changing an audio vector invalidates that track's anchor even if its ID stays
  the same. A different model, strategy or layout version starts a separate map.

Changed maps are saved in one transaction. A transaction advisory lock prevents
concurrent API instances from building and writing the same cache simultaneously.
Invalid cache payloads are discarded and rebuilt.

While a background update runs, the API serves the previous map with
`updating: true`. The client checks every two seconds during an update
with no visible points and every 15 seconds during other updates or while
a nonempty library awaits its first points. A partially mapped library
refreshes every minute. Polling stops for a complete map, a settled empty
library or a deferred build.
The camera keeps its position when coordinates update. The home button fits
the updated map.

Separated audio clusters can form islands. Each library can have a different
projection.
