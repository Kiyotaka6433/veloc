# Results

Everything here was measured on one Windows laptop (4 cores, 8 threads, 16 GB) on 2026-11-15 and
2026-11-16. Offline results come from the simulator; live results come from the proxy in
front of real Redis 7.4 running in Docker Desktop. The plan, with the reasoning behind
each step, is in [VELOCACHE_PLAN.md](../VELOCACHE_PLAN.md).

## 1. Offline: which misses are worth storing

Wikimedia 2019 cache traces, cache = 1 % of the working set, thresholds chosen on
requests 60–80 % and results read from the last 20 %.

| Policy | Text trace, object hit | Image trace, object hit | Image trace, byte hit |
|---|---|---|---|
| LRU (store every miss) | 19.5 % | 28.5 % | 15.1 % |
| Second-hit | 22.2 % | 39.9 % | 20.9 % |
| Frequency sketch, threshold 2 | 23.3 % | 43.8 % | 23.5 % |
| Frequency sketch, size-weighted | 26.6 % | 56.0 % | 14.6 % |
| Learned model, size-weighted | 26.7 % | 56.6–56.8 % | 14.7–15.9 % |

- Deciding what to store is worth +7 points of object hit ratio on text and +28 on images.
- At this scale (20 M requests, full-size objects) the learned model (LightGBM, 200 trees)
  matches the tuned sketch rule: level on text, under 1 point ahead on images. It does not
  meet the 2-point bar the plan set for it here. Section 2 is a setting where it does.
- Size weighting trades byte hit ratio for object hit ratio; α = 0.5 is the balanced setting.

- **Admission only helps a small cache.** On the text trace the frequency rule (threshold
  2) leads LRU by 4.5 points at a 1 % cache and 5.5 at 10 %, but trails it by 11 points at
  50 % and by 15 when the cache holds everything (60.4 % against 75.8 %): with nothing to
  protect, every rejected first request is a lost hit.

Raw output: `bench/results/evaluate-upload-day00-20m-c01.txt`,
`bench/results/baselines-*.csv` (large caches: `baselines-text-day00-large-cache.csv`).

## 2. Live: proxy and real Redis against the simulator's prediction

![Predicted against measured object hit ratio](live-benchmark.svg)

**Setup.** Image trace, object sizes scaled to 1/16 and capped at 1 MB so the cache fits a
laptop. The trace is split by time:

- *Tuning slice* — the first 1,000,000 requests. The model is trained on its first 60 %,
  thresholds for the sketch rule and the model are chosen on the next 20 %.
- *Benchmark slice* — the next 300,000 requests (214,445 objects), which neither training
  nor tuning has seen. Cache 33.6 MB (5 % of the slice's working set), 500 requests/s
  open-loop, origin adding a fixed wait of about 25 ms, first 20 % discarded as warm-up.

Three runs per arm, each from an empty Redis and a freshly started proxy. Figures are the
mean, with the lowest and highest run in brackets.

**This is a cold start.** The admission arms never filled their cache in 300,000 requests
(no evictions). Measured live with the cache already warm, the frequency rule reaches
26.7 % and the model 28.1 %, against 12.7 % for LRU cold (simulated: 28.9 %, 31.9 % and
13.7 %). See section 6, "Warm, live".

| Arm | Predicted object hit | Measured object hit | Measured byte hit | Latency p50 | Latency p99 | Stores to Redis | Redis evictions | Redis memory |
|---|---|---|---|---|---|---|---|---|
| Redis LRU, store every miss | 13.6 % | 12.73 % (12.72–12.76) | 5.28 % | 26.7 ms | 52.5 ms (34.7–79.3) | 261,752 | 248,936 | 34.5 MB |
| Redis LFU, store every miss | 16.1 % | 14.39 % (14.35–14.44) | 6.64 % | 26.9 ms | 60.8 ms (36.8–82.6) | 257,790 | 245,873 | 34.6 MB |
| Size-weighted sketch (α 0.75, threshold 1) | 19.4 % | 19.30 % (19.23–19.34) | 3.19 % | 24.6 ms | 35.5 ms (30.6–41.5) | 20,175 | 0 | 20.8 MB |
| Learned model (α 0.75, threshold 1) | 22.9 % | 22.61 % (22.28–22.81) | 3.12 % | 25.1 ms | 97.8 ms (36.6–219.5) | 53,036 | 0 | 27.0 MB |

Zero failed requests and zero wrong-sized responses in all twelve runs.

**The learned row was measured later than the other three**, after the model's content-type
input was changed to one column per type (section 4). The other arms do not use the model
and were not rerun. The learned arm was run twice, three runs each, in the daytime with
the laptop in use: 22.57 % (22.32–22.72) and 22.61 % (22.28–22.81); the table shows the
second batch. With the earlier encoding, run at night on an idle machine, it measured
22.88 % (22.87–22.89) against a prediction of 22.90 %. The simulator puts the two
encodings 0.03 point apart, so the 0.3-point drop is the machine, not the model: the
daytime runs skipped 1,200 to 10,600 cache lookups each because Redis exceeded its 50 ms
budget, against 300 to 1,100 at night, and the quietest daytime run (1,181 skipped)
reached 22.81 %. Both earlier sets are kept: `bench/results/live-learned-batch1/` and
`bench/results/live-learned-single-number/`.

What this shows:

- **The simulator predicts the live system.** The sketch arm lands within 0.1 point of
  its prediction; the learned arm within 0.1 point on an idle machine and 0.3 under it on
  a busy one (see above). The two store-everything arms land 0.9 and 1.7 points under theirs.
- **Why the store-everything arms fall short:** Redis counts its own per-key bookkeeping
  against the memory limit, its LRU and LFU are sampled approximations, and under 260,000
  writes some lookups exceed the proxy's 50 ms Redis budget and are served from the origin.
- **Hit ratio is repeatable.** The spread between runs is at most 0.11 point on an idle
  machine and 0.5 point on a busy one, smaller than the gaps between arms (1.7 to 6.6
  points).
- **Admission beats eviction-only caching.** The tuned sketch rule is +6.6 points over
  Redis LRU and +4.9 over Redis's own LFU, with 8 % of the writes and no evictions.
- **Here the learned model clears the 2-point bar:** +3.3 points over the tuned sketch
  rule, live, on requests it never saw. It stores 2.6 times as many objects as the sketch
  rule (it can accept a small object on first sight; a counter cannot) and still causes no
  evictions.
- **Model cost in the request path:** 0.6 to 1.0 % of about 237,000 admission decisions
  per run took longer than the 2 ms budget and fell back to the second-hit rule (0.08 to
  0.3 % in the night runs). A score itself takes well under the budget (section 5); the
  overruns are the scoring thread waiting for a CPU.
- **Byte hit ratio goes the other way here** (3.2 % against 5.3–6.6 %): both rules prefer
  small objects, and a cold cache holds few large ones. With a warm cache the simulator
  says this reverses (8.2 % against 6.1 % for LRU), but live it only rose to about 5.6 %,
  roughly level with LRU (section 6). If origin cost is per byte rather than per request,
  use a smaller α.
- **Tail latency is the noisy number.** p50 is stable everywhere; p99 for the
  store-everything arms ranged from 35 to 83 ms between runs, for the sketch arm from 31
  to 42 ms, and for the learned arm from 37 to 219 ms in the daytime runs (32 to 36 ms at
  night). Treat p99 differences as indicative only.
- Request history kept by the proxy: 4.5 MB per arm, outside the cache budget.

An earlier single run on the first 300,000 requests, with a threshold tuned for a
different cache size, is kept in `bench/results/live-v1/` (sketch arm 16.73 % measured
against 16.74 % predicted). The table above replaces it.

Raw output: `bench/results/live/`; tuning output:
`bench/results/evaluate-upload-scaled-tune-1m.txt`. The table and chart are produced by
`python bench/summarize.py bench/results/live --svg docs/live-benchmark.svg`. The steps to
reproduce the whole thing are in the README.

## 3. Prefetching the next request of a session

**This is a demonstration of a mechanism on synthetic sessions, not a claim about real
users.** The cache traces carry no sessions, so the workload is generated: shop sessions
that walk through user → order list → order → tracking → catalogue item with fixed
probabilities, including sessions that stop early and steps a predictor cannot guess (an
older order, a random item). The predictor is trained on 50,000 such sessions and tested
on different ones from the same generator.

Setup: 6,000 measured sessions per run (about 20,300 requests) after 400 warm-up
sessions, 40 new sessions a second, about 300 ms between a session's requests, origin
wait about 25 ms, every miss stored, prefetched responses kept 30 s. The same sessions
are replayed with prefetching off and on, three times.

Median latency per step, mean of three runs:

| Step | Requests | Hit ratio, off | Hit ratio, on | p50, off | p50, on |
|---|---|---|---|---|---|
| user page (first request, nothing to predict from) | 4,798 | 0.2 % | 0.2 % | 28.2 ms | 28.7 ms |
| order list | 4,920 | 17.9 % | 97.5 % | 27.8 ms | 3.9 ms |
| order | 3,766 | 0.6 % | 78.3 % | 28.1 ms | 4.5 ms |
| tracking | 2,957 | 0.6 % | 97.4 % | 28.0 ms | 3.9 ms |
| catalogue item (500 items, cached either way) | 3,889 | 91.5 % | 90.3 % | 3.7 ms | 3.9 ms |
| all requests | 20,330 | 22.2 % | 69.7 % | 27.7 ms | 5.3 ms |

- **What it buys:** the three predictable steps go from about 28 ms to about 4 ms at the
  median, and the share of all requests answered from the cache rises from 22 % to 70 %.
- **What it costs:** 78 % of prefetches were used (13,383 issued, 10,438 used per run);
  the rest were fetched for nothing. The origin served 17.6 % more requests in total.
- **Where it cannot help:** the order step tops out near 78 %, because some users open an
  older order than the one fetched ahead; and the first request of a session is never
  faster.
- **Tail latency (p99):** in the two undisturbed runs, the order-list and tracking steps
  fell from about 33 ms to about 7 ms. p99 over all requests did not move (about 32 ms
  either way), because 30 % of requests still go to the origin.
- **One run of the three was disturbed** in both modes (something else on the laptop:
  p99 around 135 ms with prefetching off and on, 662 Redis timeouts). It is included in
  the means above. In that run the limiter did its job: 101 prefetches were skipped and
  326 were not stored, and no client request failed.
- Zero failed requests in all six runs.

Raw output: `bench/results/journeys/`; reproduce with `bash bench/run-journeys.sh`, and
summarise with `python bench/summarize_journeys.py bench/results/journeys`.

## 4. Does the model go stale?

The model (16 inputs, one column per content type) was trained once, on the first
600,000 requests of day 0. It is compared here,
on later traffic, with a model retrained on the 1,000,000 requests just before each test
slice. Same cache size (33.6 MB), same rule (α 0.75, threshold 1), 300,000 requests per
slice, simulator only. Times are approximate.

| Test slice | After training | LRU | Frequency rule | Old model | Fresh model | Old − fresh |
|---|---|---|---|---|---|---|
| Day 0, request 1 M (the benchmark slice) | minutes | 13.60 % | 19.36 % | 22.87 % | 22.87 % | 0.00 |
| Day 0, request 20 M | about 3 hours | 17.36 % | 24.00 % | 27.18 % | 27.20 % | −0.02 |
| Day 0, request 60 M | about 9 hours | 14.26 % | 19.80 % | 22.74 % | 22.78 % | −0.04 |
| Day 1, request 1 M | about 24 hours | 13.41 % | 19.23 % | 22.51 % | 22.51 % | 0.00 |
| Day 1, request 20 M | about 27 hours | 13.42 % | 19.16 % | 22.19 % | 22.16 % | +0.03 |

- **No measurable staleness over 27 hours.** The old model is within 0.04 point of a
  freshly trained one everywhere, which is inside the run-to-run noise of the live
  benchmark (0.11 point).
- **Its lead over the frequency rule holds:** 2.9 to 3.5 points on every slice.
- **Why:** the model has no feature that names an object. It works from counts and gaps,
  and how those relate to future requests is a property of the traffic's shape, which did
  not change in a day. Which objects are popular changes constantly; that lives in the
  request history, not in the model.
- **Limits:** one day ahead, same site, same week. A change in traffic mix (a different
  site, a different cache size) is a different question and was not tested. The fresh
  models reuse the old threshold; retuning could only favour them.

**A flaw this experiment exposed.** The tools numbered content types in order of first
appearance in a file, and day 1's file starts in a different order than day 0's. The
model would have read day 1's content types wrongly. With a deliberately shifted
numbering the old model's result on the day-1 slice moved from 22.54 % to 23.92 %:
upward, by chance, but a 1.4-point change from an encoding accident, larger than any
staleness effect being measured.

Two fixes followed. The tools now number content types in one fixed order
(`--route-classes`, the same list the proxy is configured with). And the model no longer
receives content type as a single number, which a tree can only split as "below 4" or
"above 4": it receives nine 0/1 columns, one per type. The model was retrained and
retuned (the same rule won: α 0.75, threshold 1), and the table above is from the new
model. Hit ratio barely moved (22.87 % against 22.90 % on the benchmark slice; content
type carries about 0.5 % of the model's gain), so this is a correctness fix, not a
performance one.

Raw output: `bench/results/staleness/`; the earlier encoding's results, including the
shifted-numbering run `day1-misnumbered-*`, are in its `single-number-encoding/` folder;
reproduce one row with
`bash bench/staleness.sh <label> <trace.gz> <skip>`.

## 5. Model scoring cost

Measured with JMH 1.37 (`./gradlew :proxy:jmh`, two forks, sample mode): one single-row
call to ONNX Runtime from Java, inputs taken in turn from the model's golden rows. Budget
2,000 µs. Laptop otherwise idle.

| Model | Threads | p50 | p99 | p99.9 | p99.99 |
|---|---|---|---|---|---|
| Shipped, 192 trees, depth 6 | 1 | 52 µs | 288 µs | 809 µs | 3,539 µs |
| Shipped | 4 at once | 70 µs | 534 µs | 3,260 µs | 21,108 µs |
| 30 trees, depth 3 (section 6) | 1 | 37 µs | 262 µs | 857 µs | 4,487 µs |
| 30 trees, depth 3 | 4 at once | 48 µs | 219 µs | 574 µs | 1,312 µs |

- A score is well inside the budget: the median is 2–4 % of it on one thread.
- The budget is crossed in the far tail: about 1 in 10,000 scores on one thread, and about
  1 in 1,000 with four threads scoring at once. That matches the live learned arm's
  over-budget fallbacks (0.15 % warm, 0.1–0.3 % at night). The tail is the CPU being
  shared, not the trees.
- **Under contention the small model's tail is much shorter** (p99.9 574 µs against
  3,260 µs). That corrects the note in section 6, which was based on a single-threaded
  Python loop. It is still not worth the 0.3–0.4 point of hit ratio the small model
  loses. A fallback costs one decision made by the second-hit rule, not a failed request.
- An earlier plain timing loop gave p50 38 µs and p99 175 µs; JMH's sample mode is the
  more careful measurement and replaces it.

Raw output: `bench/results/jmh/score-benchmark.txt`. Benchmark:
`proxy/src/jmh/java/io/velocache/proxy/model/ScoreBenchmark.java`.

## 6. Model experiments, and what the live benchmark really measures

Run on 2026-11-17 to look for a better model. Simulator only, apart from the warm live run
at the end of the first subsection; the shipped model
(`upload-scaled-hits`) is unchanged. The bar for a change was set before starting: at
least +0.3 point on the tuning slice's validation window (where settings are chosen) and
again on the benchmark slice. Noise between runs is about 0.1 point.

### The benchmark is a cold start

Neither admission arm in the live benchmark ever filled its cache: both ended with no
evictions, using 20.8 MB and 27.0 MB of a 34.6 MB Redis. Admitting about 5–18 % of misses,
300,000 requests are not enough to fill 33.6 MB from empty. The table in section 2
therefore measures a **cold start**, from an empty cache with no request history.

The same 300,000 requests, simulated after the first 1,000,000 have already warmed the
cache and the request history:

| Arm | Cold (as in the live benchmark) | Warm |
|---|---|---|
| LRU, store every miss | 13.6 % | 13.7 % |
| LFU, store every miss | 16.1 % | 16.6 % |
| Size-weighted frequency rule | 19.4 % | **28.9 %** |
| Learned model | 22.9 % | **31.9 %** |
| Byte hit ratio, LRU / frequency rule / model | 5.9 / 3.2 / 3.2 % | 6.1 / 8.2 / 7.8 % |

- **Warm, admission is worth +15 points over LRU in the simulator, not +6.6**, and it wins
  on bytes as well there. Live, the gain over LRU is smaller and the byte win does not hold
  up (next subsection).
- The learned model's lead over the frequency rule is **3.0 points warm**, against 3.5
  cold. The warm numbers agree with the tuning slice's own test window (28.5 % and 31.9 %).
- Caveat: the warm run's mean object size (3,506 bytes against 3,129) feeds the rule's size
  term, so the two columns are not perfectly like for like.

Raw output: `bench/results/model-experiments/fill-cold.txt` and `fill-warm.txt`.

### Warm, live

Run overnight on 2026-11-17 to check the warm figures against real Redis. Each run
replays the first 1,300,000 requests through a fresh proxy and an empty Redis, and
measures only the last 300,000: the same benchmark slice as section 2, after 1,000,000
requests have filled the cache. Same cache (33.6 MB), rules (α 0.75, threshold 1 for both),
rate and origin as section 2. Three runs per admission arm, about 43 minutes each. LRU was
not rerun, since warming changes its simulated figure by only 0.1 point.

| Arm | Simulated, warm | Measured object hit | Measured byte hit | Latency p50 | Stores to Redis | Redis evictions | Keys at end |
|---|---|---|---|---|---|---|---|
| Size-weighted frequency rule | 28.88 % | **26.69 %** (26.27–26.91) | 5.65 % | 24.3 ms | 60,700 | 28,000 | 31,800 |
| Learned model | 31.92 % | **28.10 %** (27.71–28.36) | 5.59 % (5.04–6.65) | 25.8 ms | 198,100 | 138,300 | 59,300 |

Zero wrong-sized responses. Two of the frequency rule's runs measured 26.91 % and 26.90 %.
The third stalled for about 17 minutes partway through: the sender fell 1,049 s behind and
89 requests failed, most likely because the laptop paused. Even so, it measured 26.27 %.
The learned arm's second run was on a busy machine (p99 153 ms, against 33 and 41 ms).

- **The cache now fills.** Both arms evict tens of thousands of objects, where the cold
  runs evicted none, so this measures steady state.
- **Warm beats cold, live: +7.4 points for the frequency rule, +5.5 for the model**
  (against 19.30 % and 22.61 % in section 2). Against live cold LRU (12.73 %), admission is
  worth about +14 to +15 points.
- **The model still leads, by 1.2 points live** (1.4 counting only the frequency rule's
  two clean runs), against 3.0 simulated. That is below the 2-point bar section 2's cold
  run cleared. The warm, live lead is the more honest figure for a proxy that runs for long.
- **Both arms land under the simulator, the model by more** (−2.2 and −3.8 points). Most of
  the difference is Redis's own bookkeeping, about 150 bytes per key, counted against the
  memory limit. The model keeps nearly twice as many (smaller) objects, so it pays nearly
  twice as much. Simulated with the cache cut by that estimate, the frequency rule gives
  27.9 % (at 28.8 MB) and the model 29.2–30.5 % (at 24.6–28.8 MB; its 59,000 keys put it
  near the low end). The last point or so for each arm is Redis's sampled eviction, the same
  shortfall the store-everything arms showed in section 2.
- **Byte hit ratio does not reverse live.** Both arms measured about 5.6 %, against 8.2 %
  and 7.8 % simulated, and no better than LRU's cold live figure (5.28 %) by much. The
  simulated byte advantage (section 6, above) is not confirmed.
- **Model cost:** 1,451 of 959,000 admission decisions (0.15 %) went over the 2 ms budget in
  the first run.

Closing the gap is the next subsection.

Raw output: `bench/results/live-warm/` (`plan.txt` holds the simulator's prediction, and
`run.log` the whole run). Command:
`SKIP=0 WARMUP=0.76923077 CACHE_BYTES=33560079 THRESHOLD=1 ALPHA=0.75
MODEL_VERSION=upload-scaled-hits LEARNED_THRESHOLD=1 LEARNED_ALPHA=0.75
SCORES=data/exp-1300k-shipped.f32 ARMS="velo learned" bash bench/run-benchmark.sh
data/cache-u-00.gz 1300000 500 3`.

### Charging Redis's real memory cost

**Measured.** Twenty thousand keys at each of four body sizes, written into Redis 7.4 with
the proxy's own key and value layout. Redis spends about **145 bytes per key** on its own
bookkeeping, and rounds each value up to the allocator's next size class (jemalloc: four
classes per power of two). That predicts the measured memory per key within 4 bytes at
60, 300, 3,000 and 20,000-byte bodies. A 60-byte object costs about 225 bytes of
`maxmemory`, a 3,000-byte one about 3,200.

This is `RedisMemory` in `core`. The simulator charges it when asked
(`LruSimulator.chargeRedisMemory()`, `--redis-memory` in `replay-plan` and `evaluate`).
The size-weighted rules can use it in place of body size (`--redis-cost` offline,
`velocache.arms.<arm>.redis-cost=true` in the proxy).

**The simulator now predicts the live system again:**

| | Old prediction | Charging Redis memory | Measured live |
|---|---|---|---|
| Frequency rule, warm | 28.88 % | 27.04 % | 26.69 % (26.90 % without the stalled run) |
| Learned model, warm | 31.92 % | 28.37 % | 28.10 % |
| Redis LRU, cold (section 2) | 13.60 % | 12.93 % | 12.73 % |
| Frequency rule and model, cold | 19.36 %, 22.87 % | unchanged (the caches never fill) | 19.30 %, 22.61 % |

What is left (0.2–0.3 point) is Redis's sampled eviction. Byte hit ratio is still
over-predicted (7.6 % and 6.9 % against 5.7 % and 5.6 % live), so it remains a simulator
figure to treat with care.

**Retuning with the cost charged.** The tuning slice was re-run with `--redis-memory`, the
validation window choosing as always (`bench/results/redis-memory/evaluate-*.txt`):

| Rule | Chosen before | Chosen with Redis memory charged | Warm benchmark slice, predicted | Measured live, before → after |
|---|---|---|---|---|
| Frequency rule | α 0.75, threshold 1 | **α 1, threshold 1.5** | 27.04 % → **28.02 %** | 26.69 % → **27.44 %** (27.55, 27.33) |
| Learned model | α 0.75, threshold 1 | **α 0.75, threshold 1.5** | 28.37 % → **29.97 %** | 28.10 % → **29.37 %** (29.29, 29.45) |

Admitting less pays once each object's real cost is counted: a threshold of 1 let in small
objects whose bookkeeping crowded out better ones. The model gains more than the frequency
rule, and its lead returns to **1.95 points** predicted. These are the settings
`deploy/vm/compose.yml` uses.

**Measured live** (same warm protocol, two runs per arm, 0 errors;
`bench/results/live-warm-retuned/`): +0.75 point for the frequency rule and +1.27 for the
model, a lead of **1.93 points** against 1.95 predicted. Both stay 0.6 point under their
prediction, the sampled-eviction gap seen before. The model's evictions halved (about
67,000 per run, was 138,000), and its byte hit ratio rose to 6.9 % (was 5.0–5.6 %); the
frequency rule's is 5.2 %. The second model run overlapped a 2½-minute build on the same
laptop and was the higher of the two.

**Weighting by Redis cost instead of body size is not adopted.** On validation it tied or
lost slightly (model 29.18 % against 29.33 %; frequency rule 26.49 % against 26.53 %). At its
own validation picks it would reach 30.50 % for the model on the warm slice, but choosing it
for that reason would be choosing on the benchmark slice.


### Admitting freely until the cache is first full

The obvious fix for a cold start: admit every miss without asking the rule until the cache
is full for the first time. Caffeine's W-TinyLFU does the same with a cache that is not
yet full. Added to the simulator as `LruSimulator.fillFreely()`, off by default
(`tools replay-plan ... --fill-freely` prints it next to the usual arms).

| | Frequency rule, cold | Model, cold | Frequency rule, warm | Model, warm |
|---|---|---|---|---|
| Rule decides from the start | 19.36 % | 22.87 % | 28.88 % | 31.92 % |
| Free fill until first full | 20.03 % | 23.30 % | 28.65 % | 31.64 % |

- Cold: +0.7 and +0.4 points, and byte hit ratio roughly doubles (3.2 % to 6.2 %).
- Warm: −0.2 and −0.3 points. Under strict admission the cache turns over slowly, so the
  one-off objects let in during the free fill are still being flushed out a million
  requests later.
- A first version kept filling freely whenever an eviction left a few bytes of slack. That
  let one-off objects in for ever and cost the model 1.3 points warm. Free filling has to
  end for good once the cache has been full.
- **Verdict: a trade, not a win.** It helps a proxy that restarts often and costs one that
  runs for long. Not enabled in the proxy, which would also need Redis's own memory figure
  (`used_memory`, including Redis's per-key overhead) to know when it is full.

### Changes to the model

All variants use the same 16 inputs, are trained on the same 600,000 requests, and are
tuned on the same validation window over α 0.5, 0.75, 1 and thresholds from 0.5 to at
least 3, wider (up to 15) for the small models, whose first picks sat at the edge. No
final pick sits at the edge of its grid.

| Variant | Trees | Best validation | Against shipped | Verdict |
|---|---|---|---|---|
| Shipped: up to 200 trees, depth 6 | 192 | 31.27 % | — | — |
| 100 trees, depth 5 | 100 | 30.93 % | −0.34 | worse |
| 50 trees, depth 4 | 50 | 30.85 % | −0.42 | worse |
| 30 trees, depth 3 | 30 | 30.93 % | −0.34 | worse |
| Score never falls as frequency rises (monotone) | 171 | 31.24 % | −0.03 | tie |
| Training rows weighted by (mean size / size)^0.75 | 200 | 31.11 % | −0.16 | worse |
| + online first-sight return rate, per type and size, and global | 111 | 31.48 % | +0.21 | fails: −0.4 on test, −2.7 warm |
| + online first-sight return rate, per type and size | 89 | 31.17 % | −0.10 | fails: −0.6 warm |

"Warm" compares each variant with the shipped model at the variant's own validation pick:
both at α 0.75, threshold 1 for the first prior version, both at α 1, threshold 2 for the
second. A side observation: at α 1, threshold 2 the shipped model itself reaches 33.7 % on
the warm slice, against 31.9 % at its chosen α 0.75, threshold 1. The setting of the rule
matters more than any model change tried here. It is not adopted. That would be choosing a
setting on the benchmark slice, and the validation window (requests 600,000–800,000, with
the cache already warm) had α 1, threshold 2 in its grid and did not pick it. Which setting
wins changes from one stretch of traffic to the next by more than the model changes do.

- **Smaller models save little at the median** (22 µs against 15 µs per score through the
  ONNX Runtime Python binding; most of the cost is the fixed price of a call). JMH from Java
  later showed one thing this loop missed: with four threads scoring at once, the 30-tree
  model's p99.9 is 574 µs against 3,260 µs (section 5). That is not worth 0.3–0.4 point of
  hit ratio at today's fallback rate of 0.1–0.3 %.
- **Monotone constraints are free.** They tie on hit ratio and guarantee that a more
  frequently requested object never scores lower, all else being equal, a property worth having in a policy that
  can be audited. A candidate for the next model, not adopted today.
- **Weighting rows by size cost is redundant.** The rule already multiplies the score by
  (mean size / size)^α, and size is a model input. Building the size cost into the training
  target changes nothing in expectation. Weighting the rows only moves the trees' attention.
- **A drifting input hurts.** The online return rate of first sights is the one input that
  could tell the model something new about an object it has never seen. Its global version
  drifts outside the range seen in training, and the model extrapolates badly. The
  per-bucket version adds nothing the trees had not already learned from type and size. The
  prototype is `ml/experiments/first_sight_prior.py`. It needed exactly the trace rows the
  Java reader keeps (malformed lines and zero-byte responses are skipped, and sizes are
  rounded, not truncated). Without that, every row after the first skipped line was paired
  with the wrong request.

**Conclusion: no model change cleared the bar.** The shipped model stays. The finding that
matters is the cold start: the live benchmark understates what admission is worth. A warm
live run (above) confirms that admission gains much more once the cache is full. It also
shows that the model's lead over the frequency rule shrinks to 1.2 points under Redis's
per-key overhead.

Commands: `python ml/train_admission.py ... --trees N --depth D`, `--monotone`,
`--weight-alpha A`. Results are in `bench/results/model-experiments/`.

## 7. A second trace family: Twitter's key-value cache (E4)

Does any of this carry over to a different kind of cache? Twitter published a week of
traces from its Twemcache clusters (Yang et al., OSDI 2020). Cluster 52 was used: its first
25,000,000 reads, about 27 minutes of traffic, from the start of the 93 GB file (only the
first 300 MB was downloaded). The converter `bench/twitter_to_tsv.py` turns them into the
Wikimedia layout: reads become requests, size = key + value, and the key's namespace (its
part before the second ':') plays the role of content type.

It is a very different workload: 2.96 M objects averaging **246 bytes** (Wikimedia images:
3,129 bytes after scaling), and a hit ratio of 88 % with an unlimited cache. At these sizes
Redis's bookkeeping (about 145 bytes a key) is more than half of what a key costs, so
everything here is simulated with `--redis-memory`.

Same protocol, scaled to the trace (`bench/twitter_e4.sh`). The tuning slice is the first
5,000,000 reads: the model is trained on 60 % and settings are chosen on the next 20 %.
The benchmark slice is the next 1,500,000, measured warm. The cache is 10.5 MB, 5 % of the
tuning slice's working set.

| Policy | Test window of the tuning slice | Warm benchmark slice |
|---|---|---|
| LRU, store every miss | 64.15 % | 63.96 % |
| Redis-style sampled LFU, store every miss | — | **64.63 %** |
| Frequency rule (α 0.5, threshold 3) | 62.73 % | 62.43 % |
| Model trained on Twitter (α 1, threshold 0.5) | 64.62 % | 64.36 % |
| Wikimedia model, unchanged (α 0.5, threshold 0.1) | 64.41 % | 64.18 % |
| Admission oracle (knows the future) | 69.20 % | — |

- **On this workload admission is not worth it.** A model retrained on Twitter gains 0.4
  point over LRU and still loses to Redis's own LFU eviction by 0.3. The frequency rule
  loses 1.5 points to LRU: most objects come back (one-hit wonders are 5 % of requests,
  against 43 % in the Wikimedia slice), so turning first sights away mostly turns away future
  hits. The oracle's 69 % shows there is headroom, but neither rule finds it.
- **The model learns that, and admits almost everything.** The retrained model admits
  88 % of misses; its gain comes from turning away the 12 % least likely to return.
- **The Wikimedia model transfers without harm, and without much help either:** +0.2 over
  LRU, with the content-type inputs blanked because Twitter's namespaces mean nothing to it.
  The model generalises in the sense that it does not break, but the gain on images does
  not appear on small key-value objects.
- **Byte hit ratio:** all rules except "store everything" lose bytes here (65.7 %, 67.1 %
  against 68.1 % for LRU), since α > 0 favours small objects.

Model training: 200 trees (early stopping did not trigger), validation AUC 0.91. Raw output
is in `bench/results/twitter-c52/`. The Twitter model and the converted trace are not in
git (`ml/models/`, `data/`); `bench/twitter_e4.sh` rebuilds both.

## 8. A rule that steps aside when it loses

Sections 1 and 7 show two places where turning misses away costs hits: a cache that is large
for its data, and Twitter's traffic. An adaptive arm (`--adaptive` in the simulators,
`adaptive: true` for an arm of the proxy) wraps any rule and uses it only while it earns more
hits than storing every miss. It finds out by running both choices in miniature on a sample of
the keys ([design](design.md#admission-rules)). Its three constants were fixed before the first
of these runs and not changed afterwards.

Simulated, object hit ratio:

| Trace and cache | Store everything (LRU) | Rule alone | Rule, adaptive | It ended with |
|---|---|---|---|---|
| Wikimedia text, 1 % of distinct bytes, frequency rule | 20.7 % | 25.2 % | **25.2 %** | the rule |
| Same, 10 % | 48.1 % | 53.6 % | 51.7 % | the rule |
| Same, 25 % | 61.9 % | 60.4 % | **61.9 %** | everything |
| Same, 50 % | 71.4 % | 60.4 % | **71.4 %** | everything |
| Same, 100 % | 75.8 % | 60.4 % | **75.8 %** | everything |
| Wikimedia images, warm, 33.6 MB, frequency rule | 13.0 % | 28.0 % | 27.8 % | the rule |
| Same, model | 13.0 % | 30.0 % | 29.8 % | the rule |
| Wikimedia images, warm, everything fits, frequency rule | 54.5 % | 39.7 % | **54.5 %** | everything |
| Same, model | 54.5 % | 33.6 % | **54.5 %** | everything |
| Twitter, warm, frequency rule | 64.0 % | 62.4 % | **64.0 %** | everything |
| Same, model | 64.0 % | 64.4 % | **64.4 %** | the rule |

- **It picked the better of the two in all eleven cases**, and where the rule loses it gives
  exactly LRU's figure, because it starts by storing everything and never saw a reason to
  change.
- **It pays for being careful.** It changes over only when the lead is beyond luck, and the
  cache then needs time to forget what it stored before. At a 10 % cache on the text trace that
  cost 1.9 points against using the rule from the start; on images, 0.2.
- **It chooses between two options, not the best of all.** At a 25 % cache the second-hit rule
  (64.3 %) beats both of its choices, and on Twitter Redis's LFU eviction (64.6 %) still wins.

**Deciding sooner (22 December).** At a 10 % cache it changed to the rule only after 4.1 of 9.8
million requests. Three changes were tried, chosen on this text trace and then checked on the four
traces of section 9:

| | Text, 10 % | Tencent photos, 5 % | CloudPhysics disk, 1 % | The other five |
|---|---|---|---|---|
| Before | 51.7 % | 22.2 % | 20.3 % (13 changes) | |
| Shadows of 65,536 objects instead of 4,096 | 52.0 % | not run | not run | |
| Earlier hits fade 8 times faster | 53.0 % | 23.4 % | **10.3 %** (61 changes) | within 0.1 point |
| **Count only once the shadows are full** (kept) | 52.1 % | 22.3 % | 20.3 % (13 changes) | within 0.06 point |

- **A larger sample hardly helps.** The lead was real long before, but it was outweighed by the time
  when the cache was still filling, and storing everything was bound to look better.
- **Forgetting faster helps where the traffic settles, and is a disaster where it doesn't.** On the disk
  trace the choice flipped 61 times, and every flip makes the cache forget what it had learned.
- **So the count now starts when the shadow that stores everything is first full.** That needs no new
  constant, and nowhere did it cost more than 0.06 point. It is a small gain: most of the 1.9 points are
  the time the cache needs to forget what it stored before the change. The tables in this section and in
  section 9 were measured before it.

**Live, against real Redis.** The benchmark slice from a cold start with the frequency rule
(α 1, threshold 1.5), and the first 40,000 requests of the same slice with a cache that holds
all of them:

| Arm | 33.6 MB, 300,000 requests, one run: predicted → measured | Everything fits, 40,000 requests, five runs: predicted → measured (each run) |
|---|---|---|
| LRU, store everything | 12.9 % → 12.8 % | 16.6 % → 15.1 % (14.0, 16.2, 13.2, 16.3, 15.9) |
| Frequency rule | 19.1 % → 19.1 % | 9.7 % → 9.6 % (9.6, 9.4, 9.6, 9.6, 9.6) |
| Frequency rule, adaptive | 18.1 % → **18.5 %** | 16.6 % → **15.6 %** (16.1, 15.9, 15.8, 15.9, 14.4) |

- On the small cache it changed to the rule once and kept it. Where everything fits it never
  changed, in any run, and it is level with LRU: the half point between them is smaller than the
  spread between runs.
- The low runs (14.0, 13.2 and 14.4 %) are those where Redis stalled. Storing everything sends
  it fifteen times as many writes as the rule does, and a proxy whose Redis does not answer
  within 50 ms goes to the origin for a moment. Those runs had a 95th percentile latency of 0.7
  to 3.2 seconds, against about 50 ms in the others. The simulator knows nothing of such stalls.

Raw output: `bench/results/adaptive/` and `bench/results/adaptive-text-day00.csv`. The text
rows are `tools simulate data/cache-t-00.gz --sizes 0.01,0.1,0.25,0.5,1`, the others
`tools replay-plan ... --adaptive` with the settings of sections 6 and 7.

## 9. Traffic nothing here was tuned on

The settings and the model were made on Wikimedia images. This section runs them, exactly as
shipped, on four public traces from other systems ([libCacheSim's
collection](https://github.com/cacheMon/cache_dataset)): photo downloads at Tencent, Meta's
key-value cache, Meta's CDN and the disk of one virtual machine (CloudPhysics). Nothing was
retrained or adjusted, before or after seeing the results. Of the first 3,000,000 requests of
each trace, two thirds only fill the cache and the last 1,000,000 are measured. Simulated, with
Redis's real memory cost. Cache sizes are a share of all distinct bytes.

Object hit ratio:

| Trace and cache | LRU | Redis LFU | Frequency rule | Wikimedia model | Rule, adaptive | Model, adaptive |
|---|---|---|---|---|---|---|
| Tencent photos, 5 % | 19.4 % | 20.0 % | **24.0 %** | 23.5 % | 22.2 % | 21.0 % |
| Tencent photos, 1 % | 9.7 % | 12.3 % | 16.7 % | **16.8 %** | 16.6 % | 16.7 % |
| Meta key-value, 5 % | 68.9 % | 70.9 % | 73.5 % | **74.4 %** | 73.4 % | 74.3 % |
| Meta key-value, 1 % | 61.2 % | 63.2 % | 63.1 % | **63.7 %** | 63.1 % | 63.7 % |
| CloudPhysics disk, 5 % | 15.0 % | 14.4 % | 35.7 % | **36.7 %** | 32.9 % | 34.0 % |
| CloudPhysics disk, 1 % | 11.2 % | 11.4 % | 19.3 % | **21.1 %** | 20.3 % | 20.7 % |
| Meta CDN, 5 % | **54.9 %** | 54.5 % | 43.8 % | 48.8 % | **54.9 %** | **54.9 %** |
| Meta CDN, 1 % | 41.2 % | **50.4 %** | 41.6 % | 45.0 % | 41.2 % | 41.2 % |

- **On three of the four systems the rule and the model carry over**, with 2 to 22 points over LRU.
  The largest gain is on disk traffic, where scans read many blocks once.
- **On Meta's CDN at 5 % they lose 6 to 11 points.** The adaptive arm noticed and stored
  everything, which gave LRU's figure.
- **The adaptive arm has a price.** On Tencent's photos at 5 % it changed late and kept only 1.6
  of the model's 4.1 points. On the CDN at 1 % it stayed with storing everything and missed 3.8
  points the model would have won.
- **Redis's own LFU is the one to beat in two places.** On the CDN at 1 % it is 5.4 points ahead of
  the model, and on key-value at 1 % it is level with the rule. LRU alone would be too easy a
  comparison there.
- **Byte hit ratio falls on most of them**, because the settings favour small objects. The model
  against LRU at 5 %: Tencent 17.4 % against 20.6 %, key-value 43.8 % against 55.7 %, disk 8.6 %
  against 4.0 %, CDN 2.5 % against 95.4 %. Where bytes are what you pay for, α has to be 0 or
  close to it.
- The model's lead over the plain rule is −0.5 to 1.8 points outside the CDN. Most of the gain is
  the rule's, as on Wikimedia.

The start of a trace is not the whole trace: 3,000,000 requests are 12 to 13 minutes at Tencent and
in Meta's key-value cache, 13 hours on the CDN and 6 days on the disk. The two shortest say
nothing about how the settings hold up over a day.

Raw output: `bench/results/unseen/`. `bash bench/unseen.sh` downloads the traces and repeats it.

## 10. What these results do not cover

- The learned model's 3.3-point lead is for a cold start; with the cache warm it is
  1.2 points live (section 6). Both are for one cache size on one scaled slice. On the
  full-size 20 M-request trace at a 1 % cache (section 1) its lead was under 1 point, so
  the gain depends on the setting and should not be quoted as general.
- Staleness was measured one day ahead (section 4), not over weeks, and not across a
  change of site or cache size.
- The live rate is limited by the test environment, not the proxy: reaching Redis through
  Docker Desktop costs about 2 ms per round trip, and the whole stack on one laptop
  saturates near 800 requests/s. Latency figures are therefore only comparable between
  arms, not with other systems.
- Prefetching was only tested on generated sessions whose structure the predictor was
  trained on. How well real sessions can be predicted is not measured here.
- The adaptive rule (section 8) was not tested on real traffic that moves from one regime to
  the other and back. Only a unit test covers that.
- Only Wikimedia's traffic was replayed live, and for one day. The other five systems were
  simulated, over minutes to days (sections 7 and 9). The learned model's gain held on most and
  vanished on Twitter and on Meta's CDN.
- Single node, synthetic origin latency. The single-VM deploy (E3) is prepared
  (`deploy/vm/`) but has not been run on a cloud VM.
