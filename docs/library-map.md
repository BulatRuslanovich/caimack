[Documentation](README.md#music-library)

# Library map

Tracks that sound alike appear close together in the web library's 3D galaxy.
Each star represents a track. The colours group nearby songs on the 3D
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
- At close range, up to three orbits connect the centre to nearby songs.
  Each orbit passes through a selectable track. Tracks without artwork have
  a planet marker. The same songs stay on their orbits as the camera turns.
  When a marker moves behind a control or outside the view, its orbit hides
  with it. Both can reappear when you turn back.
- Use the back arrow to return to the previous view or `0` to fit the whole
  galaxy. The overview fits the current window even after a screen rotation.
  The toolbar also offers fullscreen and a shortcut to the current track.
- Once you move away from the overview, the mini-map shows the current
  view against a fixed projection of the library. A dot marks the centre of
  the view. An arrow shows the camera position when you rotate to the side.
  Click the mini-map to return to the overview.
- With the map focused, hold `W`/`S` to fly forward or back, `A`/`D` to move
  sideways and `Q`/`E` to move down or up. The arrow keys pan and Shift with
  the arrow keys rotates.

## Autopilot

Open the arrow next to **Autopilot** to choose a mode.

- **Follow music** moves to the current track and follows the player as
  tracks change. If a song is missing from the map, the camera waits for
  the next mapped song or a map update. This is the default when the
  player has a current track.
- **Explore** tours different parts of the library, visiting each mapped
  song once per circuit. Select a star first to start there. Starting from
  the overview without a selection picks a random song. This mode works
  independently of playback and is the default when the player is empty.

Neither mode starts playback or changes the queue. Moving the camera by
hand pauses autopilot until you choose **Resume**. Turning animation off
or enabling reduced motion disables Explore, camera transitions, inertia and
the pulse. Follow music still centres each new track.

## Layers and selection

Highlight a genre from the toolbar. Use the Layers menu to show or hide the
queue route, covers, constellation links, 3D orbits, the mini-map, nebulae
and animation. Nebulae include a faint dust background. The queue layer
also controls the light trail during automatic flights.
You can keep covers visible at close range with orbits turned off.
When stars overlap, the one closest to the pointer wins, with depth breaking
ties in 3D. The lasso holds the camera still and selects every visible star
whose projected centre falls inside the outline. The playback path uses
distances in the active projection and keeps up to 300 tracks closest to the
selection centre.

Use the projection button to switch between the galaxy and the Canvas 2D map.
The browser also switches to 2D if WebGL 2 is unavailable or the context is
lost. The desktop app opens the Canvas 2D map.

![Canvas 2D library map showing clusters of tracks and the area selection control](screenshots/landing/map.webp)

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
Each region contributes its songs to the tour in order of increasing distance
from its centre. Larger regions contribute more stops throughout the tour.

`GET /api/library/map` or `?projection=2d` returns the existing 2D response with
`x` and `y`. Both responses report `totalTracks` and `updating`, and each
projection has its own React Query entry.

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
`updating: true`. The frontend checks every 15 seconds while the map is empty
or updating, and every minute while a nonempty map is still missing tracks.
The camera keeps its position when coordinates update. The home button fits
the updated map.

Separated audio clusters can form islands. Each library can have a different
projection.
