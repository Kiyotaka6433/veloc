# VeloCache — Implementation Plan (revised)

A caching reverse proxy that uses a learned model to decide **which cache misses are worth storing**, and a session predictor to **warm the next request before it arrives**, with a reproducible benchmark proving (or disproving) the benefit against strong baselines.

**Assumptions I made (correct me if wrong):** solo developer, portfolio / interview project, 16 GB Windows + WSL2 machine, no budget for paid cloud.

---

## 1. What changed from the original plan, and why

| # | Original | Problem | Revised |
|---|---|---|---|
| 1 | Per-key history (timestamps, sketch) stored in the same Redis via Lua | History for rejected keys eats the 64 MB cache budget and gets evicted by `allkeys-lru` — the metadata pollutes the cache it is protecting. Adds a network round trip per miss. Redis Lua has no good hash functions for a Count-Min Sketch. | Metadata lives **in the proxy JVM**: a `long[]`-backed Count-Min Sketch plus a bounded "ghost" history table. Nanoseconds, no hop. Lua script removed. Its memory is reported as overhead. |
| 2 | Two namespaces in one Redis for the A/B test | Both arms share one `maxmemory`; they evict each other. Not a valid comparison. | **One Redis instance per arm**, identical config. |
| 3 | Only baseline is LRU | Beating LRU is easy. A one-line "cache on second request" rule removes most one-hit wonders. Without it the result is not credible. | Baselines: LRU, Redis LFU, second-hit admission, TinyLFU-style admission, and the Belady oracle as upper bound. |
| 4 | Wikimedia / Twemcache traces replayed against an e-commerce Postgres schema | Trace keys are opaque hashes; they do not map to users/orders. Neither trace has user sessions, so Model 2 has no training data. | Two workloads: **W1** real trace → generic object endpoint (admission). **W2** synthetic e-commerce journeys (prefetch), labelled honestly as synthetic. |
| 5 | Python computes training features, Java computes serving features | Train/serve skew: sketch collisions, decay, and history truncation will differ. | One Java feature extractor used by both the proxy and an offline CLI that writes the training set. Python only trains. |
| 6 | Features use wall-clock ms and hour-of-day | Replay runs faster than real time, so every time feature is wrong at benchmark time. | Features use a **logical clock** (request sequence number). Hour-of-day dropped. |
| 7 | Model 2 predicts an "endpoint template" | A template is not a fetchable key. For a handful of endpoints, LightGBM is overkill. | Order-2 Markov table with backoff + explicit template→URL binding from session context. LightGBM variant only as a stretch if it beats Markov. |
| 8 | Proxy queries Postgres directly | That is a cache-aside service, not a reverse proxy; the proxy is welded to one schema. | Real proxy in front of a small HTTP **origin-api** that owns Postgres. |
| 9 | k6 replays the trace | k6 holds traces in JS memory, cannot do ordered open-loop replay of millions of rows well. | Small Java replayer (ordered, open-loop, HdrHistogram). k6 kept for the synthetic scenarios. |
| 10 | "Verify offline lift" as a sub-bullet | This is the go/no-go decision for the whole project. | Offline simulator is **Milestone 1**, with explicit kill criteria, before any proxy code. |
| 11 | Hot-swap closes the old `OrtSession` immediately | In-flight inferences on a closed native session crash the JVM. | Reference-counted swap; old session closed when its in-flight count hits zero. |
| 12 | CI gate on 3.5 ms latency | Shared CI runners make latency gates flaky. | CI gates on the deterministic simulator hit ratio; latency is reported, not gated. |
| 13 | Terraform + K3s + S3/R2 + Next.js server | Heavy for a single-VM demo; Oracle free Arm capacity is unreliable. | Docker Compose on one VM; models as release assets; dashboard is a static build (no Node at runtime). Terraform optional. |
| 14 | No story for writes or staleness | A cache without invalidation is a demo bug waiting to happen. | GET-only caching, per-route TTL, write-through invalidation, purge endpoint. |
| 15 | "Modeled after LRB" | LRB (Song et al., NSDI 2020) learns *eviction*. This project learns *admission*. An interviewer will catch it. | Described as "learned admission, with labels based on LRB's Belady-boundary idea". |
| 16 | 35 hours for Track A | Unrealistic. | ~70–90 hours core, ~25 hours extensions. |

Also: quoted numbers ("60–80% one-hit wonders", "<1.5 ms") become **things the project measures and reports**, not claims made up front.

---

## 2. Goals, non-goals, failure conditions

**Goals**
1. Show, on a real public trace, how much learned admission improves object hit ratio, byte hit ratio, origin load and tail latency versus the five baselines at equal cache memory.
2. Show session prefetching cutting p99 on multi-step journeys, with its waste measured.
3. Everything reproducible with one command on a 16 GB laptop.

**Non-goals:** multi-node proxy clustering, learned eviction, HTTP cache-control compliance beyond basics, TLS termination, production hardening.

**The project has failed if:** the comparison is unfair (shared memory, missing baselines), results cannot be reproduced, or the write-up claims a win the data does not show. A well-measured "ML only matches second-hit admission here, and this is why" is a successful outcome.

---

## 3. Architecture

```
replayer / k6 ──HTTP──▶ velocache-proxy ──HTTP──▶ origin-api ──JDBC──▶ postgres
                          │   │
                          │   ├─ in-JVM: sketch, ghost table, ONNX scorer,
                          │   │          session table, Markov prefetcher
                          │   └─ SSE /telemetry ──▶ static dashboard
                          ▼
              redis-lru   redis-lfu   redis-velo   (one per arm, identical limits)
```

### 3.1 Request path (GET)
1. Resolve **arm** from `X-Velo-Arm` header (default from config). An arm = Redis instance + admission policy + prefetch on/off.
2. Build cache key: `v1:` + method + normalized path + sorted query.
3. Redis `GET`. Hit → return, record hit, update session state.
4. Miss → **singleflight**: `putIfAbsent` a `CompletableFuture` in a `ConcurrentHashMap`; only the owner fetches. Load runs *outside* the map call. Entry removed in `whenComplete`, including on failure.
5. Owner fetches from origin (timeout 2 s), updates sketch + ghost table, builds the feature vector, asks the arm's `AdmissionPolicy`.
6. Admit → `SET key value PX ttl`. Reject → return without storing.
7. After responding: update session, ask prefetcher, maybe schedule a warm-up.

Writes (POST/PUT/DELETE) pass through and `DEL` the matching key. `POST /admin/purge` clears a key or prefix.

### 3.2 Metadata (in-JVM, off the cache budget)
- **Count-Min Sketch:** 4 rows × 2¹⁶ counters, 4-bit, packed in `long[]`; halve all counters every N requests (aging). ~128 KB.
- **Ghost table:** fixed-size, 4-way set-associative table (like a CPU cache) keyed by 64-bit key hash → last 3 access sequence numbers and decayed frequency; a new key replaces the least recently touched slot in its set. 36 bytes per entry, sized at about 4 entries per cached object. (Built this way instead of the originally planned CLOCK map: same bound, no eviction bookkeeping.) This is what lets the model recognise a key on its second visit even though it was rejected the first time.
- Reported in results as "metadata overhead: X MB" next to every VeloCache number.

### 3.3 Admission policies (one interface, shared by simulator and proxy)
`boolean admit(Features f)` implementations: `AlwaysAdmit` (LRU / LFU arms), `SecondHit`, `TinyLfu` (admit if sketch frequency ≥ threshold), `Learned` (ONNX), `Oracle` (simulator only).

### 3.4 Features (8 floats, logical time)
`cms_freq`, `decayed_freq`, `delta1`, `delta2`, `delta3` (in requests; sentinel −1 when missing), `log2(size_bytes)`, `seen_before` (0/1), `route_class` (small integer, used as ordinal).

*Changed 2026-11-16:* 16 floats. `route_class` as one number was replaced by nine 0/1 columns `type_1..type_9`, one per content type in a fixed order (see the extensions status at the end).

Honest note for the write-up: for a never-seen key the model only has size and route class, so it largely learns "wait for the second sighting". The model's real edge is on keys seen 2+ times (inter-arrival pattern, size cost). That is exactly what the second-hit and TinyLFU baselines isolate.

### 3.5 Labels and training
- Java CLI `featurize` does two passes over the trace: reverse pass for next-access index; forward pass with a Fenwick tree for **byte stack distance** (unique bytes touched before the key is requested again). Emits features + distance as gzip CSV.
- Label `y = 1` if distance ≤ β · cache_bytes, else 0 (never re-requested → 0). β starts at 1.0 and is tuned in the simulator (admission changes what occupies the cache, so the exact LRU boundary is only an approximation).
- **Temporal split**: first 60 % train, next 20 % validation, last 20 % test. Never random.
- LightGBM binary classifier, ≤ 200 trees, depth ≤ 6. Threshold chosen on validation by simulated hit ratio, not AUC.
- Export with `onnxmltools`, `zipmap=False`, float32 input. No LightGBM categorical splits (converter support is weak).
- MLflow with local file store only — no tracking server.
- **Parity test:** 1,000 golden vectors; Python LightGBM vs Java ONNX probabilities must agree to 1e-5. Runs in CI.

### 3.6 ONNX serving
- `OrtSession` held in a ref-counted holder inside `AtomicReference`. `run()` is thread-safe; tensors and results in try-with-resources.
- `POST /admin/models/reload {version}`: admin-token protected, loads by version id from a fixed directory (no arbitrary paths), runs the golden vectors, then swaps. Old session closes when in-flight count reaches zero.
- If scoring throws or exceeds 2 ms → fall back to `SecondHit` and count it.

### 3.7 Prefetcher
- Session id from `X-Session-Id`. Bounded session table: last two route templates + bound ids (e.g. `userId`, `orderId`) extracted from URLs/responses by per-route rules.
- Order-2 Markov table with backoff to order-1, trained offline from W2 logs, loaded as JSON.
- Prefetch when `P(next) ≥ 0.70` **and** the template can be bound to a concrete URL **and** the key is not already cached.
- Runs on a virtual thread through the same singleflight. Limited by a `Semaphore` sized to 15 % of origin concurrency; skipped entirely when origin in-flight > 70 %.
- Prefetched entries: TTL 30 s, tagged, bypass admission. Metrics: prefetch precision (used before expiry / issued) and wasted origin calls.

### 3.8 Failure behaviour
Redis down or slow (> 50 ms) → serve from origin, skip cache. Origin error → propagate, never cache non-200. Model missing at startup → `SecondHit`.

### 3.9 Origin
`origin-api`: `GET /obj/{key}` (W1: returns a payload of the trace's object size from an `objects` table, generated lazily and deterministically) and the e-commerce routes for W2 (`/users/{id}`, `/users/{id}/orders`, `/orders/{id}`, `/orders/{id}/tracking`, `/catalog/{sku}`). Configurable added latency (default 20 ms) so runs are comparable across machines.

---

## 4. Stack and resource budget

Java 25 LTS (21 minimum) with virtual threads · Spring Boot (current stable 3.5+/4.x — pin at scaffold time; 3.4 is past OSS support) · Lettuce · JDK `HttpClient` · `com.microsoft.onnxruntime:onnxruntime` · HdrHistogram · Micrometer · Gradle multi-module · Python 3.12 + uv, LightGBM, onnxmltools, MLflow · Redis 7.4+ · PostgreSQL 17+ · k6 · Vite + React + Recharts (static) · Docker Compose · GitHub Actions.

| Container | RAM limit | Notes |
|---|---|---|
| velocache-proxy | 900 MB | `-Xmx400m`; rest for ONNX native memory + ghost table if off-heap |
| origin-api | 450 MB | `-Xmx256m` |
| postgres | 768 MB | `shared_buffers=192MB` |
| redis × 3 | 128 MB each | `maxmemory` set per experiment, `maxmemory-samples 10`, persistence off |
| dashboard | 0 at runtime | static files served by the proxy |

Total ≈ 2.5 GB. Keep the `.wslconfig` from the original plan (6 GB cap, sparse VHD).

**Cache sizing:** do not hard-code 64 MB. Measure the trace slice's working-set size and set `maxmemory` to 1 %, 5 %, 10 % of it; scale object sizes by a fixed factor if needed so it fits.

---

## 5. Repository layout

```
velocache/
  core/        features, sketch, ghost table, policies, simulator   (pure Java, no Spring)
  proxy/       Spring app: routing, singleflight, redis, onnx, prefetch, telemetry, admin
  origin-api/  Spring app + Flyway migrations + seed
  tools/       CLIs: featurize, simulate, replay
  ml/          train_admission.py, train_markov.py, export_onnx.py, golden vectors
  bench/       k6 scripts, run-benchmark.sh, results/, plots
  dashboard/   Vite app
  deploy/      docker-compose.yml, redis.conf, optional terraform/
  docs/        design.md, results.md
```

---

## 6. Milestones

Each ends with something demonstrable. Do them in order; M1 decides whether M2+ keep the same story.

**M0 — Data and scaffolding (6 h)**
Gradle skeleton, Compose file, CI running tests. Download a trace, take a ~20 M request slice, write a stats script.
*Done when:* a table shows request count, unique keys, one-hit-wonder %, working-set bytes, size distribution.
Traces (availability confirmed 2026-11-15):
- **Primary — Wikimedia 2019 caching dataset:** https://analytics.wikimedia.org/published/datasets/caching/2019/ — 21 daily gzip TSV files each for `upload/` (`cache-u`, ~1.5 GB compressed per day; fields `relative_unix, hashed_path_query, image_type, response_size, time_firstbyte`) and `text/` (`cache-t`, ~100 MB per day; same minus `image_type`). Start with one `text` day for fast iteration, then one `upload` day for the headline result. `image_type` becomes `route_class`.
- **Secondary — Twitter cache-trace:** https://ftp.pdl.cmu.edu/pub/datasets/twemcacheWorkload/open_source — zstd CSV (`timestamp, key, key_size, value_size, client_id, op, ttl`), CC-BY-4.0, 2.8 TB total, so take one cluster's first chunk only.

Local toolchain found: Java 26, Python 3.13, Docker 29 + Compose v5, Node 24, Git. Missing: Gradle (use the wrapper), uv, k6 (run via Docker image).

**M1 — Offline simulator and go/no-go (14 h)**
`core`: sketch, ghost table, features, policies, byte-capacity LRU/LFU simulator, Belady oracle. `tools featurize` and `tools simulate`.
*Done when:* miss-ratio curves for LRU, LFU, SecondHit, TinyLFU, Oracle at 1/5/10 % cache sizes are plotted.
*Status 2026-11-15:* sketch, ghost table, feature extractor, policies, LRU simulator, Belady, stack-distance labels and `tools simulate` are built and unit-tested (the LRU simulator and the stack-distance labels are cross-checked against each other). First real run (Wikimedia text day 00: 9.83 M requests, 2.77 M objects, 63.4 % one-hit wonders, 65.2 GB working set, mean object 23 KB) is in `bench/results/baselines-text-day00.csv`. Object hit ratio at 1 % cache: LRU 20.7 %, second-hit 24.1 %, admission oracle 29.6 %, Belady 39.3 %. The learned model's target is the gap between second-hit and the admission oracle (about 5–6 points at every size). After giving the sketch a one-million-counter floor and an aging window tied to the cache size, the sketch-threshold baseline reaches 25.2 % at 1 % cache and beats second-hit at every size, so **it is the baseline the model has to beat** (gap to the admission oracle: 3–5 points). A model of Redis `allkeys-lfu` is in the simulator; it scores at or below LRU on this trace (20.3 % at 1 %), which must be checked against real Redis in M5. `tools featurize` writes the training set (`data/features-text-day00-c01.csv.gz`, 9.83 M rows, 20.2 % positive at 1 % cache). `ml/train_admission.py` is written but has not been run. Note for M5: at 23 KB per object the live Redis runs must scale object sizes down (1 % of the working set is 650 MB). Still open: plots, training, and evaluating the trained model in the simulator.

**M2 — Model (12 h)**
Training pipeline, threshold and β tuning via simulator, ONNX export, parity test.
*Done when:* Learned is on the same plot, evaluated on the held-out last 20 %.
*Status 2026-11-15 — first model, decision rule NOT met.* LightGBM (197 trees, depth 6) trained on the first 60 % of text day 00 at a 1 % cache: test AUC 0.844; ONNX export matches LightGBM to 1.2e-7. Judged by simulated hit ratio with `tools evaluate` (threshold 0.25 chosen on the 60–80 % window, results on the unseen last 20 %):

| Policy | Object hit | Byte hit | Misses stored |
|---|---|---|---|
| LRU | 19.51 % | 25.93 % | 100 % |
| Second-hit | 22.16 % | 31.83 % | 18.4 % |
| Sketch threshold | 23.31 % | 33.87 % | 14.8 % |
| **Learned** | **23.57 %** | **35.02 %** | **1.3 %** |
| Admission oracle | 27.66 % | 37.63 % | 7.7 % |

The model beats the best heuristic by 0.26 points of object hit ratio and 1.15 points of byte hit ratio while writing about a tenth as much to the cache, and closes roughly 6 % of the gap to the oracle. That is short of the 2-point rule. Nearly all the model's gain comes from `decayed_freq`; `seen_before`, `delta3` and `route_class` contribute nothing on this trace. Per the rule below: up to 6 hours on features and labels (longer access history, β sweep, size-aware score, the `upload` trace which has a real `route_class`), then proceed and report the result as it stands.

*Status 2026-11-15 — model-improvement round. Conclusion: on this trace the learned model ties a tuned frequency sketch; it does not beat it.* Same 1 % cache, thresholds chosen on the 60–80 % window, numbers from the last 20 %:

| Policy | Object hit | Byte hit | Misses stored |
|---|---|---|---|
| LRU | 19.51 % | 25.93 % | 100 % |
| Sketch rule, threshold tuned (6) | 24.20 % | 35.96 % | 0.5 % |
| Learned, future-hits target | 23.84 % | 35.79 % | 0.9 % |
| Oracle limited to remembered keys | 24.98 % | 36.28 % | 2.3 % |
| Sketch rule, size-weighted (α = 0.75) | 26.53 % | 33.97 % | 2.5 % |
| Learned future-hits, size-weighted (α = 0.75) | 26.53 % | 34.17 % | 1.4 % |
| Sketch rule, size-weighted (α = 1) | 26.61 % | 31.10 % | 2.6 % |
| Learned future-hits, size-weighted (α = 1) | 26.73 % | 30.78 % | 1.5 % |
| Admission oracle | 27.66 % | 37.63 % | 7.7 % |

What was learned:
1. **The threshold-2 sketch baseline was under-tuned.** Tuned on validation like the model, the sketch rule alone passes the first model.
2. **Size weighting is the biggest single lever** (score × (mean size / size)^α): about +2.4 points of object hit ratio for either policy, paid for in byte hit ratio as α rises. α is a dial between the two metrics.
3. **The reuse-within-one-cache label is the wrong target for a selective policy.** Widening the boundary (0.5× → 4×) improved the unweighted model steadily (23.05 → 23.86 %); predicting future hits over the sketch window (Poisson regression) is the better-matched target and gives the best learned results.
4. **History-only admission has a ceiling of about 25 %** before size weighting; the rest of the oracle's lead needs a judgement on first sight, and the text trace has no first-sight features.
5. Net: best policy so far is +7.1 points of object hit ratio over LRU with under 3 % of misses written, and the heuristic and learned versions are within ±0.4 points of each other.

Consequences for the plan: the headline claim becomes "admission control with a tuned, size-weighted frequency sketch, and a learned model that matches it", unless the `upload` trace (which has content type, a first-sight feature) shows a learned advantage. The proxy needs both policies either way. `ml/train_admission.py --target hits` and `tools evaluate --alphas` are the commands used.

*Status 2026-11-15 — upload trace. Conclusion: the same picture at a much higher level: the learned model leads the tuned sketch rule by under 1 point, and content type gave it no first-sight advantage.* First 20 M requests of Wikimedia upload day 00 (3 h 10 min of traffic, 4.60 M objects, 57.5 % one-hit wonders, working set 366.9 GB, mean object 79.8 KB, nine content types), 1 % cache (3.67 GB). Thresholds chosen on the 60–80 % window, numbers from the last 20 %. Full output: `bench/results/evaluate-upload-day00-20m-c01.txt` and `-widegrid.txt`; whole-slice baselines at 1/5/10 %: `bench/results/baselines-upload-day00-20m.csv`.

| Policy | Object hit | Byte hit | Misses stored |
|---|---|---|---|
| LRU | 28.54 % | 15.10 % | 100 % |
| Second-hit | 39.92 % | 20.88 % | 11.5 % |
| Sketch rule (threshold 2) | 43.81 % | 23.46 % | 2.6 % |
| Learned, future-hits target | 44.51 % | 23.53 % | 1.9 % |
| Oracle limited to remembered keys | 43.93 % | 24.14 % | 0.9 % |
| Admission oracle | 43.05 % | 24.73 % | 4.6 % |
| Sketch rule, size-weighted (α = 0.5) | 55.35 % | 19.37 % | 2.6 % |
| Learned future-hits, size-weighted (α = 0.5) | 55.08 % | 19.92 % | 8.0 % |
| Learned reuse, size-weighted (α = 0.5) | 56.77 % | 15.87 % | 5.2 % |
| Sketch rule, size-weighted (α = 0.75) | 55.99 % | 14.61 % | 3.1 % |
| Learned future-hits, size-weighted (α = 0.75) | 56.57 % | 14.72 % | 8.9 % |
| Sketch rule, size-weighted (α = 1) | 56.12 % | 13.06 % | 2.9 % |
| Learned future-hits, size-weighted (α = 1) | 56.12 % | 13.39 % | 15.9 % |

What this adds to the text-trace findings:
1. **Admission matters far more on image traffic.** The plain sketch rule is +15 points of object hit ratio over LRU (text: +4), and size weighting adds another +12 (text: +2.4), for about **+28 points over LRU** while storing under 3 % of misses. Object sizes here span six orders of magnitude, so which objects fill the cache matters as much as which are popular.
2. **The learned model has a small edge, well short of the 2-point rule.** Unweighted it is +0.7 points over the sketch rule. With each policy's α and threshold chosen on validation, the sketch rule reaches 55.99 % (α = 0.75), the future-hits model 56.57 % (α = 0.75) and the reuse model 56.77 % (α = 0.5): +0.6 to +0.8 points. At a fixed α the sign is not even stable (the reuse model is +1.4 at α = 0.5 and −0.7 at α = 0.75), and the learned policies store two to five times as many objects to get there. Extending the sketch rule's threshold grid to 32 did not change its result.
3. **Content type did not help.** `route_class` carries 0.1 % of the model's gain; frequency (`cms_freq`, `decayed_freq`) carries over 99 %. The hope that a first-sight feature would give the model an edge is not borne out on this trace.
4. **The "admission oracle" is not an upper bound here.** It stores what LRU would have kept, and a frequency rule beats it (43.81 % vs 43.05 %). Likewise the size-weighted policies pass Belady's object hit ratio on the whole slice (53.99 %), because farthest-next-access is optimal only when all objects are the same size. Both are still useful reference lines, but the write-up must not call either one "the best possible".
5. **The object/byte trade-off is steep.** Going from α = 0 to α = 1 buys +12 points of object hit ratio and costs about 10 points of byte hit ratio. Which one to optimise depends on whether the origin's cost is per request or per byte; α = 0.5 is the balanced setting.

**Decision taken (per the rule below):** the 2-point rule is not met on either trace after the improvement round, so the project proceeds with the honest headline: *admission control with a size-weighted frequency sketch gives +7 (text) to +28 (images) points of object hit ratio over LRU at a 1 % cache, and a learned model matches it (ahead by under 1 point on images, level on text) rather than beating it.* The proxy carries both policies so the benchmark can show them side by side.

**Decision rule:** Learned beats SecondHit and TinyLFU by ≥ 2 points of object hit ratio at some cache size → proceed as planned. Otherwise spend at most 6 more hours on features (size-aware score `P(reuse)/size`), then proceed anyway and report the honest finding; the systems work is still valid.

**M3 — Proxy core (16 h)**
origin-api, proxy request path, per-arm Redis, singleflight, admission policies wired from `core`, fail-open, invalidation, Micrometer metrics.
*Done when:* integration tests (Testcontainers) pass, including: 100 concurrent misses on one key → exactly 1 origin call; Redis killed mid-test → requests still succeed.
*Status 2026-11-15 — built; the two Redis-container tests are written but have not run (Docker was not running).* What exists:
- `origin-api`: `GET /obj/{key}?size=N&type=png` returns N bytes derived from the key and its version, after a fixed 20 ms wait; `PUT`/`DELETE` bump the version; `/admin/stats` counts reads and writes. **Change from §3.9:** no Postgres for trace replay. The object size travels in the URL (the replayer knows it from the trace), so an `objects` table would add a moving part and no information. Postgres comes back with the e-commerce routes in M6.
- `proxy`: the request path of §3.1 in `ProxyService` (no web-framework types, so it is tested directly), `SingleFlight`, per-arm state in `Arm` (cache, policy, request history behind one lock, counters), `LettuceCacheStore` behind a `CacheStore` interface, `FailOpenStore` (a failed cache call counts as a miss and Redis is left alone for 1 s), writes forwarded and then removed from every arm, `POST /admin/purge` (token-protected, by key or prefix), `GET /admin/stats`, Micrometer counters `velocache_*` per arm. Policies available to an arm: `always`, `second-hit`, `sketch` (threshold and size weighting α); the learned policy arrives with M4.
- Three decisions made while building: (1) every request updates the history, hits included, exactly as the simulator does, otherwise live frequencies would differ from the ones the model was trained on; (2) singleflight is keyed by arm and key, so one arm's traffic cannot hide another arm's misses; (3) a fetch that overlaps a write is not stored (each arm has a write counter that is checked before storing), which closes all but a few microseconds of the stale-store race.
- Tests: 23 pass without Docker, including 100 concurrent misses on one key → exactly 1 origin call, cache failing midway → every request still answered, a write during a fetch → nothing stale stored, and the whole proxy over real HTTP against a small test origin. A live run with no Redis at all served every request from the origin. **Not yet verified:** `RedisIntegrationTest` (TTL, prefix purge, Redis container stopped mid-test); run `./gradlew :proxy:test` with Docker Desktop started.

**M4 — ONNX in the proxy (8 h)**
Scorer, ref-counted hot reload, fallback, JMH microbenchmark of score latency.
*Done when:* reload under load drops zero requests; p99 scoring time is measured and recorded.
*Status 2026-11-15 — built and tested.* `proxy/model`: `OnnxModel` (ONNX Runtime 1.32.0, one thread per call; understands both the regressor and the classifier export), `ModelHolder` (count of users per model: a replaced model is closed by whoever brings its count to zero, so never while a request is inside it and never late), `ModelRegistry` (versions are names inside one directory, never paths; a version goes into use only after reproducing its `golden.csv` scores to 1e-4), `LearnedPolicy` (same `score × (mean size / size)^α ≥ threshold` rule as the simulator; falls back to second-hit and counts it when no model is loaded, scoring fails, or a score exceeds the 2 ms budget), `POST /admin/models/reload`, and an arm policy `learned`. The policy now runs outside the arm's history lock, so scoring does not serialise requests.
- Tests (8, all pass; they use the two real upload-trace models, committed under `proxy/src/test/resources/models`, 1.7 MB): Java reproduces the 1,000 recorded scores of both models; path-like version names are refused; a model whose check fails does not replace the one in use; 8 threads scoring through 40 reloads lose no request and all 40 replaced models are closed.
- Scoring time, one thread, 200 trees of depth 6: p50 61 µs, p99 145 µs, p99.9 300 µs (budget 2,000 µs). Measured with a plain timing loop after warm-up, **not JMH** (change from the plan: it answers the question the budget asks without another build plugin; use JMH if the number ever needs defending).
- Not done: the learned arm has not been run against real Redis (that is M5).

**M5 — Replayer and benchmark (14 h)**
`tools replay`: ordered, open-loop at fixed rate, sends trace sequence number, records latency from intended send time (avoids coordinated omission). `run-benchmark.sh`: for each arm → flush Redis, restart proxy, replay, discard first 20 %, write JSON. Three runs per arm.
*Done when:* `docs/results.md` has hit ratios, origin requests saved, p50/p95/p99, Redis `evicted_keys`, write count, metadata overhead — with run-to-run spread, and a check that real Redis numbers track the simulator.
*Status 2026-11-15 — replayer, benchmark script and a first live result are done; three runs per arm and the learned arm are not.* `tools replay-plan` (the simulator's prediction for a scaled slice) and `tools replay` (ordered, open-loop, latency from the due time, 10 s ramp-up) exist; `bench/run-benchmark.sh` runs the three arms against real Redis; results and their limits are in `docs/results.md`.
- **Result** (300,000 image-trace requests, sizes scaled 1/16, 34.3 MB cache = 5 % of the working set, 500 requests/s, one run per arm): object hit ratio measured vs predicted — lru 12.6 % vs 13.3 %, lfu 14.1 % vs 15.5 %, velo (size-weighted sketch) **16.73 % vs 16.74 %**. The admission arm made 10,329 Redis writes against 263,972, caused no evictions, used 6.8 MB of the 34.3 MB, and had p99 28.9 ms against 44.3 ms. Zero failed requests.
- **The simulator tracks real Redis**, exactly for the admission arm and within 0.8–1.4 points for the store-everything arms (Redis per-key overhead, sampled eviction, and lookups that exceeded the 50 ms budget under heavy writing).
- **Bugs and limits that only the live run exposed**, all fixed:
  1. The 50 ms Redis budget was also applied to opening the connection, so the first call after start-up failed and Redis was skipped for a second. Connecting now has its own 1 s limit.
  2. One timeout made the proxy back off Redis for a second. It now takes three failures in a row.
  3. A write Redis refuses (value does not fit) was treated as "Redis down". It is now counted separately, and objects larger than the cache are not offered at all, as in the simulator.
  4. All commands shared one connection, so one large write delayed every lookup behind it. Reads and writes now use separate small pools (`velocache.redis-connections`), with a 500 ms budget for writes.
  5. The replayer's HTTP client opened a connection per request when given a virtual-thread executor, and a full-rate start against cold servers overflowed their accept queue (each refused attempt costs 3 s on Windows). Fixed with the default executor, a ramp-up, and `server.tomcat.accept-count=2000`.
- **Environment limit:** Redis behind Docker Desktop costs about 2 ms per round trip from Windows (about 500 writes/s per connection), and the whole stack on this laptop saturates near 800 requests/s. Hence 500 requests/s and 8 connections per arm. `Thread.sleep(20)` in the origin takes about 25–31 ms on Windows.
- **Open at that point:** three runs per arm for spread; retune the threshold for the 5 % cache; train a model on the scaled slice and run the learned arm live; plots. All four are closed by the next entry.

*Status 2026-11-16 — M5 is complete: four arms, three runs each, tuned without touching the benchmark data.*
- **Protocol:** the trace is split by time. Tuning slice = first 1,000,000 requests (model trained on its first 60 %, thresholds chosen on the next 20 %); benchmark slice = the next 300,000 requests. `tools` gained `--skip`, `--size-scale`, `--max-object` and `--cache-bytes` for this, `ml/score_features.py` scores a later slice with an exported model, and `bench/summarize.py` builds the table and chart.
- **Result** (33.6 MB cache = 5 % of the benchmark slice's working set, 500 requests/s; mean of three runs, predicted in brackets): Redis LRU 12.73 % (13.6), Redis LFU 14.39 % (16.1), size-weighted sketch α 0.75 threshold 1 **19.30 % (19.4)**, learned model α 0.75 threshold 1 **22.88 % (22.9)**. Run-to-run spread of hit ratio is at most 0.11 point. Zero failed requests in twelve runs.
- **The 2-point rule is met in this setting:** the learned arm is 3.6 points ahead of the tuned sketch rule, live, on unseen requests. On the full-size 20 M-request trace at a 1 % cache it was under 1 point ahead, so the honest claim is "helps in some settings", not "always better". The model stores 2.6 times as many objects as the sketch rule because it can accept a small object on first sight.
- **Model in the request path:** 187 of 237,187 decisions (0.08 %) exceeded the 2 ms budget and fell back to second-hit.
- **Noisy number:** p99 latency of the store-everything arms varied between 35 and 83 ms across runs; p50 is stable.
- **Not done:** how fast the model goes stale across days; JMH for scoring cost.

**M6 — Prefetch (12 h)**
W2 generator (Markov journeys with noise and abandoned sessions), Markov trainer, session table, binding rules, limiter, k6 journey scenario.
*Done when:* results show p99 per journey step with prefetch on vs off, prefetch precision, and extra origin load.
*Status 2026-11-16 — done.* Built: shop routes on the origin (`JourneyController`), `tools journey-train` and `tools journey` (generator, trainer, session driver), `JourneyModel` / `SessionTable` / `Prefetcher` in the proxy, `bench/run-journeys.sh`, `bench/summarize_journeys.py`.
- **Result** (6,000 sessions per run, three runs, prefetch off vs on): median latency of the order-list, order and tracking steps fell from about 28 ms to about 4 ms; cache hit ratio over all requests rose from 22 % to 70 %; 78 % of prefetches were used; the origin served 17.6 % more requests. p99 of the predictable steps fell from about 33 ms to about 7 ms in the two undisturbed runs; p99 over all requests did not move. One run was disturbed by other load on the laptop in both modes and is reported as such.
- **Changes from §3.7 and §3.9:** no Postgres (responses are derived from the ids; a database would add a moving part and no information); the journey model is a line-based text file, not JSON; the load driver is `tools journey`, not k6 (nothing extra to install, and it shares the generator with the trainer); "used" is tracked in the proxy's memory rather than by tagging the stored entry.
- **Bug found by the live run:** the session driver closed its HTTP client before the last sessions had finished, which showed up as about 1 % failed requests. Fixed by closing in the right order.
- **Honest limit:** the predictor is trained and tested on the same generator. This shows the mechanism and its cost, not how predictable real users are.

**M7 — Write-up (6 h)**
README with architecture diagram, one-command reproduction, results, a "when this does not help" section (origin faster than ~2 ms; data fits in RAM), and limitations (single node, synthetic sessions, admission-only).
*Status 2026-11-16 — done.* `README.md` now leads with the results, an architecture diagram, one-command reproduction (`bench/reproduce.sh`, with a `QUICK=1` mode), "When this does not help" and "Limitations"; `docs/design.md` explains each design choice. Added for the write-up: a simulation at 50 % and 100 % cache sizes, which shows admission losing 11 to 15 points to plain LRU once the cache holds most of the data (`bench/results/baselines-text-day00-large-cache.csv`). The unused Postgres service was removed from `deploy/docker-compose.yml`.

**Extensions (≈ 25 h, optional, in this order)**
- E1 Dashboard: SSE stream of per-second arm metrics; side-by-side charts; buttons for flash crowd (Zipf α = 1.1), scan of 50k one-off keys, journey load.
- E2 CI regression gate: simulator on a 1 M-request slice; fail if Learned hit ratio drops > 1 point from the committed baseline.
- E3 Deploy: Compose on one free-tier VM; Terraform only if time allows.
- E4 Second trace (Twemcache) to test whether the model generalises or needs retraining.

*Status 2026-11-16 — E1 and E2 done. Updated 2026-12-07: E4 and JMH done; E3 tested end to end locally, not yet deployed to a cloud VM (needs a cloud account).*
- **E1 dashboard:** `GET /admin/dashboard`, one static file served by the proxy (`proxy/src/main/resources/dashboard.html`), no Node and no build step. It polls `/admin/stats` once a second instead of using a server-sent stream (same picture, nothing new on the server to keep correct). The load buttons became a command, `tools demo scan|flash`, and `bench/run-demo.sh` starts everything with an 8 MB cache per arm. In the scan demo the admission arm ends at about 54 % object hit ratio against about 40 % for the store-everything arms. Two things the first tries showed: a full-rate start against just-started servers failed a sixth of the requests (fixed with a 15 s ramp-up), and with the default 64 MB cache nothing was ever evicted, so the arms did not differ.
- **E2 regression gate:** `HitRatioRegressionTest` (core) and `LearnedRegressionTest` (proxy) replay a seeded generated trace (`SyntheticTrace`, 200,000 requests) and fail if object hit ratio drops more than one point below the committed baselines. Change from the plan: a generated trace, not a 1 M-request slice of the real one, because CI has no trace file (1.5 GB, not in the repository).
- Also added: unit tests for `TraceSlice` (skip, limit, scaling, cap).
- **Model experiments (2026-11-17), simulator only, shipped model unchanged.** The bar was +0.3 point on validation and on the benchmark slice. Nothing cleared it. Smaller trees lost 0.3–0.4 and barely cut scoring time, since the ONNX call overhead dominates. Monotone constraints on the two frequency inputs tied (a candidate for the next model). Size-weighted training rows lost 0.16. An online first-sight return-rate input lost on test and on the warm slice. Found on the way: **the live benchmark is a cold start.** Neither admission arm filled its cache in 300,000 requests. With a warm cache the simulator gives 28.9 % for the frequency rule and 31.9 % for the model, against 13.7 % for LRU. "Admit freely until first full" (`LruSimulator.fillFreely()`, off by default) gains 0.4–0.7 cold and costs 0.2–0.3 warm, so it was not adopted. New trainer flags: `--monotone`, `--weight-alpha`. Details are in `docs/results.md` section 6. Warm live run (overnight, 3 runs per arm, 1.3 M requests, last 300,000 measured): frequency rule 26.69 %, model 28.10 % (simulated 28.88 / 31.92). The cache filled (28k and 138k evictions). The gap to the simulator is mostly Redis's per-key bookkeeping (about 150 B per key; the model keeps about 59k keys), plus sampled eviction. The model's lead warm, live is 1.2 points, and byte hit ratio did not beat LRU (about 5.6 %). New script settings: `WARMUP`, `CACHE_BYTES`. Next idea: charge a per-key overhead in the simulator and in the size term.
- **Content type re-encoded (2026-11-16):** measuring staleness on a second trace day showed that content types were numbered by first appearance in a file, and that the model took that number as an ordinal. Now: one fixed order (`--route-classes`, default the nine upload types) and nine 0/1 input columns (`AdmissionContext.FEATURE_COUNT` = 16). Models retrained and retuned (same rule: α 0.75, threshold 1), test fixtures and the learned regression baseline replaced (0.4188, was 0.4218). Simulator on the benchmark slice: 22.87 % (was 22.90 %). Live, learned arm only, two batches of three daytime runs on a busy laptop: 22.57 % and 22.61 % (the M6 figure of 22.88 % below was the earlier encoding on an idle machine; the difference is skipped Redis lookups, see `docs/results.md` section 2). Staleness table rerun with the new model: old model within 0.04 point of a fresh one on all five slices. Scoring cost p50 38 µs, p99 175 µs.
- **Model staleness, measured 2026-11-16** (second day of the upload trace downloaded for it; `bench/staleness.sh`): the model trained at the start of day 0 is within 0.05 point of a freshly retrained model on five slices up to about 27 hours later, and stays 3.0 to 3.5 points ahead of the frequency rule. The experiment exposed a flaw: content types were numbered in order of first appearance per file, so two days disagreed. Fixed with `--route-classes`; a shifted numbering moved the result by 1.4 points, so content type as a plain number is a fragile feature.
- **Redis memory in the simulator (2026-12-07).** Measured on Redis 7.4 with the proxy's layout: about 145 B per key plus jemalloc's rounding of the value (`RedisMemory`, within 4 B of four measured sizes). `--redis-memory` charges it in the LRU and sampled-LFU simulators; `--redis-cost` uses it in the size term (arm setting `redis-cost`). Predictions with it: frequency rule warm 27.04 % (live 26.69), model warm 28.37 % (live 28.10), LRU cold 12.93 % (live 12.73). Retuned on validation with it: frequency rule α 1 threshold 1.5 (warm prediction 28.02 %), model α 0.75 threshold 1.5 (29.97 %). Measured live, warm, two runs each: 27.44 % and 29.37 % (lead 1.93, predicted 1.95). The `redis-cost` size term lost on validation and is off. Details: `docs/results.md` section 6.
- **JMH (2026-12-07):** `./gradlew :proxy:jmh`. Shipped model, one thread: p50 52 µs, p99 288 µs, p99.9 809 µs; four threads p99 534 µs. Results section 5.
- **E4 (2026-12-07), Twitter cluster 52:** first 25 M reads (300 MB of the 93 GB file), converted by `bench/twitter_to_tsv.py`, pipeline `bench/twitter_e4.sh`. Admission is not worth it there: warm, LRU 63.96 %, LFU 64.63 %, frequency rule 62.43 %, retrained model 64.36 %, Wikimedia model unchanged 64.18 %. Results section 7.
- **E3 (2026-12-07), prepared:** `deploy/vm/` (Dockerfile, compose with four Redis arms at 96 MB, `setup.sh`, README). Tested end to end on the laptop on 2026-12-09 (image build, model load, four arms under the demo load, admin token check). Fixed on the way: the proxy now waits for the origin to be healthy (it timed out on the first ~1,000 requests) and its memory limit is 768 MB (640 was too tight). A cloud VM run needs your account.

---

## 7. Metrics (definitions)

- **Object hit ratio** = hits / GETs. **Byte hit ratio** = bytes served from cache / bytes served.
- **Origin offload** = 1 − origin fetches / GETs (prefetch fetches counted against the arm).
- **Latency** p50/p95/p99 measured at the replayer, steady state only.
- **Churn** = Redis SETs and `evicted_keys` per 1k requests.
- **Proxy overhead** = miss latency − origin latency, plus hit latency, reported not promised.
- **Prefetch precision** and **prefetch waste**.

## 8. Risks

| Risk | Mitigation |
|---|---|
| Trace unavailable or too large | Confirm in M0; fall back to the other trace; work on a slice |
| Learned ≈ heuristics | Decision rule in M2; honest write-up is still a strong result |
| Laptop noise in latency numbers | Fixed injected origin latency, open-loop replay, 3 runs, report spread |
| Virtual-thread pinning | Java 25 (or 24+) removes `synchronized` pinning; on 21 use current pgjdbc/Lettuce and run with `-Djdk.tracePinnedThreads` |
| Native memory leak from ONNX | try-with-resources everywhere; soak test watching container RSS |
| Prefetch result looks circular (model learns your own generator) | Add noise/abandonment; present it as a mechanism demo, not a research claim |
