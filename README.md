# VeloCache

**Gets more out of a cache by storing less in it.** Websites keep copies of popular files in memory
so they don't have to fetch them again. Most caches keep everything they fetch, so files nobody asks
for twice push out the ones people want. VeloCache decides what is worth keeping. On real Wikimedia
image traffic it answered 22.6 % of requests from memory where Redis with LRU answered 12.7 %, with a
fifth of the writes.

![Two caches get the same requests. The one that chooses what to store ends with more hits](docs/demo.gif)

*A recording of the [demo page](https://kiyotaka6433.github.io/veloc/demo/). It simulates both caches in
the browser on made-up traffic; the measurements on real traffic are below.*

It is a caching reverse proxy that decides **which cache misses are worth storing** (with a frequency
rule and with a learned model), and can **fetch a session's next request before it arrives**. It comes
with a benchmark that replays the traffic through the proxy against real Redis, and a simulator that
predicts the outcome beforehand.

Built as a solo project in Java 25 (Spring Boot, virtual threads, Lettuce, ONNX Runtime)
with LightGBM for training. Everything below was measured on one 16 GB laptop.

**[Try the idea in your browser](https://kiyotaka6433.github.io/veloc/demo/)** ·
[Article: when caching less gives more hits](docs/when-caching-less-gives-more-hits.md)

## Results in short

![Predicted against measured object hit ratio](docs/live-benchmark.svg)

**Admission.** Same traffic, same 33.6 MB of Redis, 500 requests/s, three runs per arm on
300,000 requests that tuning never saw:

| Arm | Object hit ratio, measured | Simulator's prediction | Writes to Redis | Evictions |
|---|---|---|---|---|
| Redis LRU, store every miss | 12.7 % | 13.6 % | 261,752 | 248,936 |
| Redis LFU, store every miss | 14.4 % | 16.1 % | 257,790 | 245,873 |
| Size-weighted frequency rule | 19.3 % | 19.4 % | 20,175 | 0 |
| Learned model | 22.6 % | 22.9 % | 53,036 | 0 |

- Choosing what to store gives **+6.6 points over Redis LRU with 8 % of the writes**; the
  learned model adds **+3.3 more** from a cold start (+1.2 with the cache warm; see below).
- The simulator predicted the frequency rule to within 0.1 point and the learned model to
  within 0.3 (within 0.1 when the laptop was idle; see [results](docs/results.md)).
- **The honest caveat:** on the full-size trace (20 M requests, 1 % cache) the learned
  model was under 1 point ahead of the tuned frequency rule. It helps in some settings,
  not all. Most of the gain comes from admission itself, not from the model.
- A model trained at the start of day 0 is still within 0.04 point of a freshly
  retrained one 27 hours later.
- **These live figures are a cold start:** the admission arms never filled their cache.
  Measured live with the cache already full (1,000,000 requests first, then the same
  300,000), the frequency rule reaches **26.7 %** and the model **28.1 %**, against 12.7 %
  for LRU cold. Warm, the model's lead shrinks to **1.2 points**: it keeps many small
  objects, and Redis charges about 150 bytes of bookkeeping per key against the memory
  limit. Byte hit ratio is about 5.6 % for both, level with LRU (the simulator expected
  8 %).
- **Charging Redis's real memory in the simulator** (`--redis-memory`: 145 bytes per key
  plus the allocator's rounding, measured on Redis 7.4) predicts all three warm and cold
  live figures to within 0.4 point. Retuned on the validation window with that cost
  (threshold 1.5), the frequency rule reaches **27.4 %** and the model **29.4 %** live,
  warm (predicted 28.0 % and 30.0 %): a lead of 1.9 points, as predicted.
- **A second trace family:** on Twitter's key-value cache (cluster 52, 25 M reads, objects
  of about 250 bytes that mostly come back) admission is not worth it. A model retrained
  there gains 0.4 point over LRU and loses 0.3 to Redis LFU; the Wikimedia model transfers
  without harm and without much help ([results](docs/results.md), section 7).
- **Four systems it was never tuned on** (photos at Tencent, Meta's key-value cache and CDN, a virtual
  machine's disk), simulated with the shipped settings and model: 2 to 22 points above LRU on
  three of them. On Meta's CDN at the larger cache size it loses 6 to 11 points, and the adaptive
  mode below avoids that ([results](docs/results.md), section 9).
- **Knowing when to step aside:** an optional adaptive mode simulates both choices on a sample
  of keys and falls back to storing everything where that wins. In eleven simulated settings it
  ended with the better choice every time, at a cost of up to 1.9 points while it made up its
  mind. Against real Redis: 18.5 % on a small cache, where the rule gets 19.1 % and LRU 12.8 %,
  and level with LRU where everything fits ([results](docs/results.md), section 8).
- Model experiments (smaller trees, monotone constraints, size-weighted training, an
  online first-sight feature) found nothing that beats the shipped model; see
  [section 6 of the results](docs/results.md).

**Prefetching.** Generated shop sessions, prefetching off against on:

| Step of a session | Median latency, off | Median latency, on |
|---|---|---|
| Order list | 27.8 ms | 3.9 ms |
| Order | 28.1 ms | 4.5 ms |
| Tracking | 28.0 ms | 3.9 ms |

- Cost: 78 % of prefetches were used, and the origin served 17.6 % more requests.
- The sessions are synthetic and the predictor was trained on the same generator, so this
  shows the mechanism and its cost, not how predictable real users are.

Full tables, spread between runs, and what was not measured:
[docs/results.md](docs/results.md).

## How it works

```mermaid
flowchart LR
    client["Client or trace replayer"] -->|"GET, X-Velo-Arm, X-Session-Id"| lookup

    subgraph proxy["VeloCache proxy"]
        lookup["Cache lookup"] -->|miss| flight["Single-flight:<br/>one origin fetch per key"]
        flight --> admit{"Worth storing?<br/>frequency rule or model"}
        history["Request history:<br/>frequency sketch + ghost table"] --> admit
        prefetch["Prefetcher:<br/>next route of the session"] --> flight
    end

    lookup <-->|"hit"| redis[("Redis, one per arm:<br/>lru, lfu, velo")]
    admit -->|"yes: store"| redis
    flight --> origin["Origin API<br/>(fixed added latency)"]
```

- An **arm** is one Redis plus one admission rule. Arms never share memory, so they
  cannot evict each other's entries.
- **Request history** (how often each key was asked for, including rejected keys) lives in
  the proxy, not in Redis, so it cannot be evicted by the cache it protects.
- The **admission rule** stores a miss when `score × (mean size / size)^α ≥ threshold`,
  where the score is a frequency count or the model's prediction of future hits.
- The model is scored in the request path in about 50 µs at the median, under 0.3 ms at
  p99 (one thread, JMH). A score that fails or takes over 2 ms falls back to a simple
  rule, and a new model can be swapped in under load.
- If Redis is slow or down, requests are served from the origin.

The reasoning behind each choice is in [docs/design.md](docs/design.md).

## Reproduce

Needs JDK 25+, Docker running, Python 3.13 and Bash (Git Bash on Windows).

```bash
QUICK=1 bash bench/reproduce.sh
```

About 10 minutes on a small slice, one run per arm: checks that every step works. Its
numbers are not the published ones, and its latency tails mean little on so short a run.

```bash
bash bench/reproduce.sh
```

The published setup, about 2.5 hours. Either command downloads the trace if it is missing
(about 1.5 GB from Wikimedia), tunes on the first 1,000,000 requests, benchmarks four arms
on the next 300,000, runs the prefetching benchmark, and prints both tables. Output goes
to `bench/results/reproduce/`.

Unit and integration tests (89; two of them need Docker and are skipped without it):

```bash
./gradlew build
```

## Live dashboard

![The dashboard during the scan demo](docs/dashboard.jpg)

```bash
bash bench/run-demo.sh scan
```

Then open http://127.0.0.1:8080/admin/dashboard. The script starts three Redis arms with
an 8 MB cache each, the origin and the proxy, and sends the same generated traffic to all
three arms for three minutes: normal traffic, then a crawler requesting thousands of
objects once each on top of it, then normal traffic again. `flash` instead of `scan`
replaces the popular objects with new ones a third of the way in.

What the picture above shows: the admission arm (green) warms up more slowly, because it
waits to see an object twice, and ends well ahead (54 % against about 40 %) while writing
a fifth as much to Redis. This is a demonstration on generated traffic; the measured
results are the ones in [docs/results.md](docs/results.md).

The page is one file served by the proxy. It reads `/admin/stats` once a second and loads
nothing from anywhere else.

## Regression gate

`./gradlew build`, which CI runs on every push, includes two tests that replay a fixed
generated trace through the simulator and fail if a hit ratio drops more than one point
below a recorded baseline: `HitRatioRegressionTest` for the frequency rules and
`LearnedRegressionTest` for the committed model scored through ONNX Runtime. A change
that quietly makes caching worse fails the build without needing a trace file.

## When this does not help

Admission pays off when the cache is small compared with the traffic and the origin is
slow compared with the cache. Outside that, it costs hits:

- **The cache is large enough to hold most of the data.** Rejecting a first request only
  makes sense if storing it would push out something better. Simulated on the Wikimedia
  text trace (9.8 M requests), object hit ratio by cache size:

  | Cache, share of all distinct bytes | LRU, store everything | Second-hit rule | Frequency rule (threshold 2) |
  |---|---|---|---|
  | 1 % | 20.7 % | 24.1 % | 25.2 % |
  | 10 % | 48.1 % | 52.3 % | 53.6 % |
  | 50 % | 71.4 % | 66.2 % | 60.4 % |
  | 100 % | 75.8 % | 66.2 % | 60.4 % |

  Somewhere between 10 % and 50 % the sign flips. With everything fitting, admission
  throws away 10 to 15 points for nothing. Use plain LRU there, or let the proxy find out:
  an arm with `adaptive: true` uses its rule only while the rule earns more hits than storing
  everything. It gave LRU's figure at 25 %, 50 % and 100 %, and the rule's at 1 %. At 10 % it
  needed time to be sure and got 51.7 % ([results](docs/results.md), section 8).
- **The origin is about as fast as the cache.** A cache hit through this proxy took about
  4 ms at the median here (about half of that is reaching Redis through Docker Desktop).
  An origin that answers in a few milliseconds gains little from any cache, and nothing
  from a smarter one.
- **Origin cost is per byte, not per request.** Size weighting buys object hit ratio with
  byte hit ratio. If bandwidth is what you pay for, set α to 0 or close to it.
- **Traffic without repeats or without sessions.** If almost nothing is requested twice
  there is nothing to learn, and prefetching needs journeys whose next step is predictable
  and whose URL can be built from what the session has already seen.
- **Prefetching when the origin is the bottleneck.** It adds origin load (17.6 % here) to
  save latency. It is throttled and switched off under load for that reason.

## Limitations

- **One machine.** Client, proxy, origin and Redis share a laptop, and Redis is reached
  through Docker Desktop at about 2 ms per round trip. Latencies are comparable between
  arms, not with other systems. The stack saturates near 800 requests/s here.
- **Single proxy node.** Request history is per process; several proxies would each learn
  separately.
- **Admission only.** Eviction is left to Redis. A learned eviction policy is a different
  project.
- **Live on one trace family only.** Wikimedia over two days (no staleness a day
  later; [results](docs/results.md), section 4). Five other systems were simulated only, over
  minutes to days (sections 7 and 9). Weeks were not tested.
- **Scaled object sizes** in the live benchmark (1/16, capped at 1 MB) so the cache fits
  in a laptop's Redis.
- **Synthetic sessions** for prefetching, and a synthetic fixed origin latency.
- **Not production-hardened:** no TLS, no `Cache-Control` handling beyond a fixed TTL.

## Layout

| Path | What |
|---|---|
| `core/` | Pure Java: trace reading, statistics, frequency sketch, request history, admission rules, simulators |
| `tools/` | Command-line tools: `stats`, `simulate`, `featurize`, `evaluate`, `replay-plan`, `replay`, `journey-train`, `journey`, `demo` |
| `proxy/` | The caching proxy (Spring Boot) |
| `origin-api/` | The origin service the proxy sits in front of (Spring Boot) |
| `ml/` | Training (`train_admission.py`) and scoring (`score_features.py`) |
| `deploy/` | Docker Compose with one Redis per arm; the journey model; a single-VM kit in [deploy/vm](deploy/vm/README.md) (tested end to end locally; not yet on a cloud VM) |
| `bench/` | `reproduce.sh`, the two benchmark scripts, `staleness.sh`, `run-demo.sh`, summaries, results |
| `docs/` | [design.md](docs/design.md), [results.md](docs/results.md) |

## Reference

### Requirements

JDK 25 or newer, Docker. Gradle comes from the wrapper.

### Trace statistics

```bash
bench/fetch-trace.sh text
```

```bash
bench/fetch-trace.sh text <filename-from-the-list>
```

```bash
./gradlew :tools:run --args="stats data/<filename>"
```

The output gives request count, distinct objects, the one-hit-wonder share, the working-set
size, and the cache sizes at 1 %, 5 % and 10 % of it. Those sizes are what `CACHE_BYTES`
should be set to when starting the Redis arms.

### Baseline simulation

```bash
./gradlew :tools:run --args="simulate data/<filename> --csv bench/results/baselines.csv"
```

Replays the trace offline through LRU, second-hit admission, a sketch-threshold
(TinyLFU-style) admission, an admission oracle and Belady, at 1 %, 5 % and 10 % of the
working set, discarding the first 20 % of requests as warm-up. `--limit N` reads only the
first N requests; `--sizes` and `--warmup` change the defaults. The whole trace is held in
memory (16 bytes per request), so raise `-Xmx` in `tools/build.gradle.kts` for very long
traces.

For the `upload` trace use a slice and give the tools more memory than their 2 GB default
(the commands below are what produced the results in the plan):

```bash
./gradlew :tools:installDist
```

```bash
JAVA_OPTS=-Xmx6g tools/build/install/tools/bin/tools simulate data/cache-u-00.gz --limit 20000000
```

### Training and evaluating the admission model

Python packages are locked with official PyPI hashes (CPython 3.13, Windows x64):

```bash
python -m venv .venv
```

```bash
.venv/Scripts/python -m pip install --require-hashes -r ml/requirements.lock
```

Write the training set, train, then judge the model by simulated hit ratio. `featurize`
prints the `cache_bytes` value that `train_admission.py` needs.

```bash
./gradlew :tools:run --args="featurize data/<filename> --cache 0.01 --out data/features.csv.gz"
```

```bash
.venv/Scripts/python ml/train_admission.py --features data/features.csv.gz --cache-bytes <cache_bytes> --out-dir ml/models/run1
```

```bash
./gradlew :tools:run --args="evaluate data/<filename> --scores ml/models/run1/scores.f32 --cache 0.01"
```

`evaluate` picks the admission threshold on requests 60–80 % of the trace and reports
every policy on the last 20 %, which training never saw. `--cache` must match the value
given to `featurize`.

### Running the proxy

Start the three Redis arms, then the origin and the proxy, each in its own terminal:

```bash
docker compose -f deploy/docker-compose.yml up -d
```

```bash
./gradlew :origin-api:bootRun
```

```bash
./gradlew :proxy:bootRun
```

The proxy listens on port 8080 and forwards to the origin on 8081. A request names its
arm with the `X-Velo-Arm` header (`lru`, `lfu` or `velo`; default `velo`), and the answer
says how it was served in `X-Velo-Cache` (`HIT`, `MISS`, or `COALESCED` when the request
waited for another request's fetch of the same key).

```bash
curl -i -H "X-Velo-Arm: lru" "http://localhost:8080/obj/42?size=2000&type=png"
```

```bash
curl http://localhost:8080/admin/stats
```

| Behaviour | Detail |
|---|---|
| Arms | One Redis and one admission rule each; nothing is shared between arms |
| `adaptive: true` on an arm | Its rule is used only while it beats storing every miss; `/admin/stats` shows which one is in charge |
| Concurrent misses | Any number of requests for one missing key cause one origin fetch |
| Redis down or slow (> 50 ms) | The request is served from the origin; Redis is retried after 1 s |
| Origin errors | Passed on to the client and never stored |
| Writes (POST/PUT/PATCH/DELETE) | Forwarded, then the entry for the same path and query is removed from every arm |
| `POST /admin/purge` | Body `{"key": "/path?query"}` or `{"prefix": "/path"}`; needs `X-Admin-Token`, which is set with the `VELOCACHE_ADMIN_TOKEN` environment variable (unset = purge disabled) |
| Metrics | `/actuator/prometheus`, counters named `velocache_*` tagged by arm |
| Dashboard | `/admin/dashboard`, read-only |

### Benchmark against real Redis

```bash
CACHE_FRACTION=0.05 bash bench/run-benchmark.sh data/cache-u-00.gz 300000 500 3
```

The arguments are the trace, the number of requests, the request rate and the number of
runs per arm. The script first asks the simulator what each arm should achieve on that
slice, starts the three Redis arms with a matching memory limit, then for each arm
empties its Redis, starts a fresh proxy and replays the slice. Results go to
`bench/results/live/`: `plan.txt` (the prediction), `<arm>-run<N>.json` (hit ratios and
latency measured at the client), `<arm>-run<N>.redis.txt` (evictions and memory) and
`<arm>-run<N>.proxy.json`. `python bench/summarize.py bench/results/live` turns them into
the table in [docs/results.md](docs/results.md).

#### The published benchmark, step by step

Thresholds and the model are tuned on the first 1,000,000 requests and benchmarked on the
300,000 that follow. `<cache_bytes>` is printed by the first command.

```bash
T=tools/build/install/tools/bin/tools
S="--size-scale 0.0625 --max-object 1048576"

# 1. Cache size for the benchmark slice
$T replay-plan data/cache-u-00.gz --skip 1000000 --limit 300000 $S --cache 0.05

# 2. Features for the tuning slice and for the benchmark slice
$T featurize data/cache-u-00.gz --limit 1000000 $S --cache-bytes <cache_bytes> --out data/features-tune.csv.gz
$T featurize data/cache-u-00.gz --skip 1000000 --limit 300000 $S --cache-bytes <cache_bytes> --out data/features-bench.csv.gz

# 3. Train on the tuning slice, then choose thresholds on its validation window
.venv/Scripts/python ml/train_admission.py --features data/features-tune.csv.gz --cache-bytes <cache_bytes> \
    --target hits --out-dir ml/models/upload-scaled-hits
$T evaluate data/cache-u-00.gz --limit 1000000 $S --cache-bytes <cache_bytes> \
    --scores ml/models/upload-scaled-hits/scores.f32 --alphas 0,0.25,0.5,0.75,1 \
    --thresholds 0.02,0.05,0.1,0.15,0.2,0.3,0.4,0.5,0.7,1,1.5,2,3,4,6,8

# 4. Score the benchmark slice so the simulator can predict the learned arm
.venv/Scripts/python ml/score_features.py --model ml/models/upload-scaled-hits/admission.onnx \
    --features data/features-bench.csv.gz --out data/scores-bench.f32

# 5. Four arms, three runs each (about two hours)
SKIP=1000000 CACHE_FRACTION=0.05 THRESHOLD=1 ALPHA=0.75 MODEL_VERSION=upload-scaled-hits \
    LEARNED_THRESHOLD=1 LEARNED_ALPHA=0.75 SCORES=data/scores-bench.f32 \
    bash bench/run-benchmark.sh data/cache-u-00.gz 300000 500 3
```

Setting `MODEL_VERSION` adds a fourth arm, `learned`, which decides with that model.

Three things to know when reading the numbers:

- **Sizes are scaled.** Every object size is multiplied by `SIZE_SCALE` (default 1/16),
  and anything still over 1 MB is cut to 1 MB, so the cache fits in a laptop's Redis.
  The simulator's prediction uses the same scaled sizes.
- **The replay is open-loop.** Request *i* is due at a fixed time whatever happened to
  earlier requests, and latency is counted from that due time. The first 10 seconds ramp
  up to the target rate; the first 20 % of requests are warm-up and are not measured.
- **Redis under Docker Desktop is slow to reach** (about 2 ms per round trip from
  Windows). The proxy therefore uses 8 connections per arm in the benchmark, and the
  default rate is 500 requests/s; on this laptop the whole stack saturates near 800.

### Prefetching benchmark

```bash
bash bench/run-journeys.sh
```

Plays generated shop sessions (user → order list → order → tracking → catalogue item)
through the proxy with prefetching off and then on, three times, and writes per-step
latency, prefetch counters and origin request counts to `bench/results/journeys/`.
`python bench/summarize_journeys.py bench/results/journeys` prints the table.

How it works: a request that carries an `X-Session-Id` header is matched to a route; the
proxy remembers each session's last two routes and the ids it has seen (from URLs, and
from response bodies where the model file says so). If the model gives one next route a
probability of at least 0.7 and its URL can be built, that URL is fetched in the
background and stored for 30 seconds. To use it:

```
velocache.prefetch.model=deploy/journeys.txt
velocache.arms.<name>.prefetch=true
```

`tools journey-train` regenerates `deploy/journeys.txt`. The sessions are synthetic, so
this shows the mechanism and its cost, not how predictable real users are. Prefetching is
limited to 15 % of `velocache.prefetch.origin-concurrency` and pauses while the origin
has more than 70 % of it in flight.

### Using a trained model

A model version is a directory under `ml/models/` holding `admission.onnx` and
`golden.csv`, which is exactly what `ml/train_admission.py --out-dir ml/models/<version>`
writes. To make an arm decide with it, set in `application.properties`:

```
velocache.model-version=<version>
velocache.arms.velo.policy=learned
velocache.arms.velo.threshold=<threshold chosen by tools evaluate>
velocache.arms.velo.alpha=<alpha chosen by tools evaluate>
```

A different version can be put into use while the proxy is running:

```bash
curl -X POST -H "X-Admin-Token: $VELOCACHE_ADMIN_TOKEN" -H "Content-Type: application/json" -d '{"version":"<version>"}' http://localhost:8080/admin/models/reload
```

Before a model goes into use it must reproduce the reference scores in its `golden.csv`;
if it does not, the request is answered with 422 and the current model stays. With no
model loaded, or when a score fails or takes longer than 2 ms, the arm decides by the
second-hit rule for that request and counts it (`modelFallbacks` in `/admin/stats`).

Settings are in `proxy/src/main/resources/application.properties` under `velocache.*`.
The origin waits 20 ms before every answer (`origin.latency-ms`) so that runs are
comparable across machines.

## Licence

MIT, see [`LICENSE`](LICENSE).
