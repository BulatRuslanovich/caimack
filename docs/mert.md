# Optional recommendations module

MERT runs audio analysis on your own GPU for radio, mixes, and the library map.
The default deployment supports library browsing, playback, history, favourites,
uploads, and CPU audio analysis with recommendations disabled.

## Enable or disable with the server manager

Check the [GPU and model requirements](#weights-and-gpu-setup) first.
From your deployment directory, enable analysis.

```bash
./caimack.sh recommendations on
```

The manager picks the GPU configuration and validates it before starting the
module. See [Automatic GPU selection and AMD](#automatic-gpu-selection-and-amd)
for overrides and host requirements. Use `./caimack.sh recommendations off`
to disable the module. Reload the web app or reopen Android after toggling
recommendations. Cached weights and embeddings stay on disk.

Open the [library map](library-map.md) to watch the track count grow.
If the first tracks never appear, [check the worker logs](#worker-lifecycle-and-diagnosis).

## Manual Compose setup

On a host with NVIDIA support, add the recommendation module after the base
and image files.

```sh
docker compose -f docker-compose.yml -f docker-compose.images.yml -f docker-compose.recommendations.yml pull
docker compose -f docker-compose.yml -f docker-compose.images.yml -f docker-compose.recommendations.yml up -d
```

For source builds, use the base and module files with `up -d --build`.
The module starts MERT and sets `RECOMMENDATIONS_ENABLED=true` on the API.
For an API launched outside Docker, set that flag and `MERT_URL` explicitly.
Without the module, the API reports the capability as disabled and clients hide
radio, personalised mixes, the map, recap, and taste controls.

To disable an existing deployment, stop the GPU services explicitly and apply the
ordinary configuration again.

```sh
docker compose -f docker-compose.yml -f docker-compose.images.yml --profile recommendations stop mert mert-init
docker compose -f docker-compose.yml -f docker-compose.images.yml up -d
```

## Automatic GPU selection and AMD

`MERT_GPU_BACKEND=auto` (the default) detects NVIDIA or AMD on the local host,
preferring NVIDIA if both are present. Set it to `nvidia` or `amd` in `.env` to
override, then enable again. The selected files persist in `COMPOSE_FILE` for
subsequent lifecycle commands. The manager checks an actual GPU computation
inside the container before loading weights. A failed check restores the previous
configuration. Existing weights, model identity and preprocessing are shared by
both backends. You can switch without retraining or migrating the database.

AMD uses a separate `caimack-mert-rocm` image with PyTorch 2.8.0 and ROCm 6.4,
while NVIDIA continues to use `caimack-mert` with CUDA 12.6. These pinned builds
follow the [PyTorch installation matrix](https://pytorch.org/get-started/previous-versions/).
AMD support requires a Linux Docker host, a compatible amdgpu kernel driver and a
GPU supported by that ROCm version. Check the
[ROCm system requirements](https://rocm.docs.amd.com/projects/install-on-linux/en/docs-6.4.1/reference/system-requirements.html).
For a remote Docker host, explicitly select the GPU vendor and supply any AMD device group IDs from that host.

For manual AMD deployment, set the host device group IDs in `.env` (the manager
normally fills these automatically). Read them from the Docker host.

```sh
stat -c '%g' /dev/kfd
stat -c '%g' /dev/dri/renderD*
```

Set `MERT_KFD_GID` to the first result and `MERT_RENDER_GID` to the render node
group ID. The container maps `/dev/kfd` and `/dev/dri` and adds these groups to its
non-root user, following the [AMD container setup](https://rocm.docs.amd.com/projects/install-on-linux/en/docs-6.4.1/how-to/docker.html).
Place the AMD override **after** the recommendation module in both commands.

```sh
docker compose -f docker-compose.yml -f docker-compose.images.yml -f docker-compose.recommendations.yml -f docker-compose.mert-amd.yml pull
docker compose -f docker-compose.yml -f docker-compose.images.yml -f docker-compose.recommendations.yml -f docker-compose.mert-amd.yml up -d
```

For source builds, omit `docker-compose.images.yml` and use `up -d --build`.
ROCm images become available for a release after its image workflow completes.
Older releases published before AMD support do not contain that image.
For manual shutdown, stop `mert mert-init` with the same AMD Compose file list
before returning to the ordinary configuration.

## Weights and GPU setup

MERT-Large v1 (330M) uses official ready-made weights from
[`m-a-p/MERT-v1-330M`](https://huggingface.co/m-a-p/MERT-v1-330M), pinned to revision
`5240c2708a5acaee1007f43fb9735c7dcd0b78c9`. No training or export happens on the
server. The first embedding request populates `MERT_CACHE_PATH`, and later
workers reuse the cache. The checkpoint has separate CC BY-NC 4.0 terms. There
is no published minimum VRAM requirement. Use the manager's GPU probe to
check runtime access, then confirm a real embedding completes.

Linux Docker requires a working NVIDIA driver and NVIDIA Container Toolkit.
Check `nvidia-smi` on the host, then configure the Docker runtime using the
[official installation guide](https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html).
An error `could not select device driver "nvidia"` means Docker GPU support has
not been configured. You can still run the standard CPU deployment.

## Recommendation pipeline

1. **Analysis.** Rust checks CPU results and embeddings independently.
   Audio changes invalidate both. A new CPU analysis version refreshes waveform,
   loudness, cue points, tempo, key and fingerprint. A missing vector or a change
   in model, strategy or dimension only requires fresh embeddings when CPU data
   is current. Both jobs share one decode when due together. For MERT the worker
   converts audio to 24 kHz mono PCM, walks the
   full track in consecutive five-second windows including the tail, and sends
   up to eight windows per request to `POST /embed/windows`. The model averages
   final-layer frame activations and normalizes each result. The API weights
   the 1024-dimensional window vectors by sample count and normalizes the
   track vector. It also retains the opening section and up to three distinct
   later sections for radio reranking.
2. **Persistence and indexing.** PostgreSQL stores the track vector as `real[]`, with section vectors,
   model, strategy, dimension and source hash in `track_embeddings`. The API
   saves a full-track result only after all windows succeed. When audio
   changes, its old vector no longer matches. Deleting a track cascades to its
   embedding and the track drops out of subsequent snapshots. The index worker checks for
   changes each minute and rebuilds an in-memory snapshot from eligible rows.
   Candidate search is a dot-product scan over normalized vectors, equivalent
   to cosine similarity. It uses no vector database or approximate index.
3. **Sound similarity.** Seeded radio uses the anchor's sound to pick nearby
   candidates. The library map projects the audio-neighbour graph, so distance
   in 2D or 3D only approximates distance between embeddings. The
   [map guide](library-map.md) covers inclusion, cache and update rules.
4. **Personalization and ranking.** Radio and mixes combine listening history,
   favourites, audio features and catalog metadata. Radio applies artist and
   duplicate limits and uses tempo, key and loudness for transitions. Android's
   server-prepared offline station is refreshed by sync.

### Radio policy 4

The listener profile uses 180 days of account history with a 45-day half-life.
Tracks with at least two near-complete plays or a favourite receive a bonus.
A start followed by an immediate skip gives little evidence of interest.
Repeated recent skips extend the time penalty, even for an old favourite.
A near-complete play clears the recent skip streak for that song. A client
replay notification alone adds no positive weight. A confirmed return from
browsing can earn extra credit. Favourite membership is counted once.

Only the current manual start contributes provisional interest. Starting a
different track clears that provisional signal. Queuing a song can influence
the session without counting as a successful play. After repeated skips,
automatic continuations can return to the last successful track. Choosing
a new song or playlist keeps the station anchored to that choice.

Artist and genre preferences use a logarithmic scale per recording to limit
the influence of repeated plays. Each credit counts once per track. A request
to hear less of a track reduces its positive contribution to the profile.
Personal radio breaks score ties by listener, day and track ID. Queue ordering
discourages consecutive appearances by the same artist, including guests,
while preserving the selected tracks and discovery positions.

The profile gives small bonuses to music that worked in the same six-hour
period on a weekday or weekend in the listener's time zone. It also learns
directed pairs of near-complete plays less than 20 minutes apart on the same
device session. A pair needs two observations at least 20 minutes apart.
Automatic radio continuations cannot reinforce themselves. Learned pairs
influence both the next track and the order of the rest of the queue.
A skip streak suspends the pair bonus. Tempo follows recent successful listening.

In libraries with a strong common audio direction, recommendations blend
90% raw cosine with 10% cosine after subtracting the library mean. Small
libraries, nearly identical vectors and weak common directions fall back to
raw similarity. The library map and stored MERT vectors stay unchanged.

Players can replace the automatic queue after progress, skips and completions.
The server counts linked radio starts in the active session and considers
the upcoming protected item. After a run of familiar songs it can put a
relevant discovery first. Balanced mode aims for one in five starts, or
one in four after several successful plays. Closer and Wider use intervals
of seven and three respectively. These are soft targets. An early skip,
an upcoming discovery or a poor match can defer an opening discovery.

Each week the CPU ranker can try a strongly regularized model from 80 linked
near-complete plays and early skips per account. The latest quarter is held
out, with a one-day gap and no shared sessions. It needs both outcomes,
at least five training sessions and two test sessions. Validation requires
at least 3% lower log loss versus the reference-score baseline and AUC at
least 0.55 and no worse than baseline. The loss reduction must still reach
3% after excluding any one test session. Its score adjustment is capped at
0.065. From 1,500 examples the full model uses the latest fifth for testing,
a three-day gap and at least 200 training examples per class. If validation
fails, the ordinary personalized ranking remains available.

Home can show all three personal track shelves. Daily mixes keep the day's
ordering and recheck blocks and cooldowns when read. Popularity for picks
uses the playback time threshold from [listening stats](listening-stats.md).

New tracks need successful analysis before they can join vector searches.
A sparse library or a new account limits candidate diversity and personal
signals. Update the API and MERT together. Both the health check and
`POST /embed/windows` report the same full-track strategy. Migration 0034
removes vectors computed from a partial sample of a track. The worker
rebuilds them when recommendations are enabled. Until then, those tracks
remain playable but are excluded from vector search in radio, the library
map and offline exports. Playback events and ranking never require
a fresh GPU inference on the request path.

See the [analysis worker](../backend/crates/app/src/analysis.rs),
[index loader](../backend/crates/app/src/recommendations/index.rs), and
[ranking code](../backend/crates/reco/src/radio.rs).

## Worker lifecycle and diagnosis

The Python HTTP process starts without loading PyTorch. The first valid
embedding request starts a single GPU subprocess. While loading, it returns
`503` with `Retry-After: 5`. It accepts one inference at a time and
defers concurrent work with `503` and `Retry-After: 1`, without queuing raw
PCM. The backend retains pending work and checks it on the next analysis pass.
CPU analysis and ordinary playback continue during MERT downtime. Existing
recommendations can use saved vectors. With the feature disabled, clients
hide recommendation surfaces and the API does not request embeddings.

Idle shutdown releases the subprocess's system memory and GPU context.
The next embedding request reloads the weights from cache. The idle clock
does not interrupt a running inference. Failures and timeouts stop the worker
and back off from 30 seconds up to five minutes. See the
[timeout and memory settings](configuration.md#optional-mert).

`GET /health` on MERT's internal port 8090 reports the model and
`sleeping`, `loading`, `ready`, `busy` or `error` state. HTTP 200 confirms
the supervisor is reachable. The health check does not wake the GPU. Use
`./caimack.sh logs mert -f` to see loading stages, worker exit reasons and
correlated request IDs. `DEBUG` includes expected HTTP deferrals. If the
worker repeatedly stops idle with zero completed requests, compare the idle
timeout with the backend analysis polling interval. For failures to allocate
memory, distinguish host RAM limits from GPU VRAM in
[diagnostics](operations.md#diagnose-a-deployment).
