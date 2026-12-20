# Design

How VeloCache works and why it is built this way. Numbers are in
[results.md](results.md); the milestone-by-milestone log, including what was tried and
dropped, is in [VELOCACHE_PLAN.md](../VELOCACHE_PLAN.md).

## The question

A cache in front of a slow origin usually stores every miss and lets eviction sort it
out. On real traffic more than half of all objects are requested once and never again
(57–63 % in the Wikimedia traces used here), so most of those writes push out something
useful to store something useless. VeloCache asks two questions:

1. **Admission:** when a miss comes back from the origin, is it worth storing?
2. **Prefetching:** given what a session just asked for, is its next request predictable
   enough to fetch ahead?

It answers the first with a frequency rule and with a learned model, side by side, and
measures both against Redis doing the job alone.

## Request path

For a GET, in `ProxyService`:

1. Pick the **arm** from the `X-Velo-Arm` header. An arm is one Redis, one admission rule,
   and prefetching on or off.
2. Look the key up in that arm's Redis. A hit is returned.
3. On a miss, join the **single-flight** for that arm and key: the first request fetches
   from the origin, the others wait for its answer. 100 concurrent misses on one key cause
   one origin call (tested).
4. The fetching request records the access in the arm's request history, builds the
   feature vector, and asks the arm's admission rule. Admit → store with a TTL. Reject →
   return the response without storing it.
5. After the response, if the request carried `X-Session-Id` and the arm has prefetching
   on, the prefetcher may fetch the session's likely next URL in the background.

Writes (POST, PUT, PATCH, DELETE) are forwarded and the matching entry is removed from
every arm. A fetch that overlaps a write is not stored, so a stale response cannot be
cached by losing a race with an invalidation.

## Arms: what makes the comparison fair

Each arm has **its own Redis with the same memory limit**. Sharing one Redis between arms
would let them evict each other's entries, and the comparison would mean nothing. The
single-flight is keyed by arm as well, so one arm's traffic cannot hide another arm's
misses. A fresh proxy and an empty Redis are used for every benchmark run.

## Request history

The admission rules need to know how often a key has been asked for, including keys that
were rejected. That history lives **in the proxy's memory, not in Redis**: history kept in
the cache would use the memory it is trying to protect and would be evicted along with
everything else.

- **Frequency sketch** — a Count-Min Sketch with 4-bit counters packed into a `long[]`.
  All counters are halved periodically so old popularity fades; the period is tied to the
  cache size.
- **Ghost table** — a fixed-size, 4-way set-associative table (the layout of a CPU cache)
  from key hash to the last three access positions and a decayed frequency, 36 bytes per
  entry. A new key replaces the least recently touched slot in its set. This is what lets a
  key be recognised on its second visit even though it was rejected on the first.

In the live benchmark this history takes 4.5 MB per arm, reported next to the results
because it is memory the Redis-only arms do not spend.

Every request updates the history, hits included, exactly as the simulator does.
Otherwise the frequencies seen live would differ from the ones the model was trained on.

## Admission rules

One interface, used by both the simulator and the proxy:

| Rule | Stores a miss when |
|---|---|
| `always` | always (the Redis LRU and LFU arms) |
| `second-hit` | the key has been seen before |
| `sketch` | sketch frequency × (mean size / size)^α ≥ threshold |
| `learned` | model score × (mean size / size)^α ≥ threshold |

**Size weighting** is the single biggest lever found: a small object costs little cache
and a large one costs a lot, so the bar rises with size. α is a dial: 0 ignores size, 1
favours small objects strongly. Higher α raises object hit ratio and lowers byte hit ratio.

**Stepping aside.** Whether turning misses away pays depends on how large the cache is for its
traffic, and no property of the traffic alone says so. An arm with `adaptive: true` tries both
choices all the time, in miniature (`Adaptive`): two shadow caches of about 4,096 objects, keys
and sizes only, follow the same hashed sample of keys. One stores every miss, the other asks
the rule. Scaling the cache down together with the keys keeps the hit ratio about the same
(Waldspurger et al., "Cache Modeling and Optimization using Miniature Simulations", ATC 2017).
Real misses are decided by whichever shadow is ahead.

- It starts by storing everything. An empty cache has nothing to protect.
- Only requests that exactly one shadow would have served count. If the two were equally good,
  their difference would be a random walk, so the choice changes when the lead passes three
  standard deviations of one. Older evidence fades, halving every 32,768 sampled requests.
- The rule is asked once more for each sampled request its shadow misses. That is nothing for
  the sketch. With a model it is one extra score, and a cache under about 8,000 objects samples
  every request.

It is off by default, because the published benchmark compares the rules themselves.

**What an object really costs.** Redis counts about 145 bytes of its own bookkeeping per
key against `maxmemory`, and rounds each value up to the allocator's next size class
(`RedisMemory`). A 60-byte body costs about 225 bytes. The simulators can charge this
(`--redis-memory`), which is what made their warm predictions match the live runs; tuning
is done with it on. The size term can use the same cost instead of the body size
(`--redis-cost`, arm setting `redis-cost`), but that did not win on the validation window
and is off.

## The model

- **Features (16):** seven about history and size (sketch frequency, decayed frequency,
  the gaps between the last three accesses, log₂ of the size, whether the key was seen
  before) and nine 0/1 columns, one per content type. Content type has no order, so it is
  not fed in as a single number: a tree would then split on "type number below 4", which
  means nothing. A type outside the nine sets no column.
- **Time is counted in requests, not milliseconds.** A replay runs faster or slower than
  the original traffic, so wall-clock features would be wrong at benchmark time.
- **One feature extractor.** The Java code that computes features in the proxy is the
  same code that writes the training set. Python only trains. This removes the usual
  source of train/serve mismatch.
- **Target:** the number of future hits within the sketch's window (Poisson regression).
  The first target tried, "re-requested within one cache-worth of traffic", was worse for
  a selective policy.
- **Split by time, never at random:** train on the first 60 %, choose thresholds on the
  next 20 %, report on what follows. Thresholds are chosen by simulated hit ratio, not AUC.
- LightGBM, up to 200 trees of depth 6 (192 after early stopping), exported to ONNX. A
  score takes about 50 µs at the median on one thread, 0.3 ms at p99 (JMH,
  `./gradlew :proxy:jmh`).

What the model can and cannot know: for a key never seen before it has only size and
content type. Over 99 % of its gain comes from the two frequency features. Its measured
edge over the sketch rule comes from accepting some small objects on first sight, which a
counter cannot do.

## Serving the model

- A model version is a directory name inside one configured folder, never a path.
- Before a version goes into use it must reproduce 1,000 reference scores recorded at
  training time (`golden.csv`). A model that fails the check does not replace the current
  one.
- **Replacing a model under load:** each model counts its current users. A replaced model
  is closed by whoever brings that count to zero, so never while a request is inside it
  (closing a native ONNX session in use crashes the JVM) and never late. Tested with 8
  threads scoring through 40 reloads.
- **Budget:** a score that fails or takes over 2 ms is replaced by the second-hit rule for
  that request, and counted. In the live benchmark this happened for 0.1 to 1 % of
  decisions, depending on how busy the machine was.

## Prefetching

- The proxy keeps, per session, the last two routes and the ids it has seen (from URLs,
  and from response bodies where the model file gives a pattern).
- An order-2 Markov table says what usually follows those two routes; with too few
  examples it falls back to the last route alone.
- A prefetch is issued only when one next route has probability ≥ 0.7 **and** its URL can
  be built from ids the session has already seen.
- It goes through the same single-flight as a normal miss, so a real request that arrives
  while the prefetch is in flight waits for it instead of fetching again.
- Prefetched responses bypass admission and live for 30 s.
- **Prefetching is the first thing dropped under load:** at most 15 % of the origin's
  concurrency, and none while the origin has more than 70 % of it in flight.

## When things fail

| Failure | Behaviour |
|---|---|
| Redis slow (> 50 ms) or down | Serve from the origin. After three failures in a row, leave Redis alone for 1 s |
| Redis refuses a write (value too large) | Counted separately; not treated as "Redis down" |
| Origin error | Passed to the client, never stored |
| No model, or scoring fails or is slow | Second-hit rule for that request |
| Prefetch fails | Nothing stored; no client request is affected |

## How the results are made trustworthy

- **The simulator runs the proxy's own code** (same sketch, ghost table, rules), so it
  predicts what the live system should do. The live benchmark then checks that
  prediction against real Redis: the admission arms land within 0.1 point of it on an
  idle machine, and within 0.3 on a busy one.
- **Tuning never sees the benchmark data.** Model and thresholds come from the first
  1,000,000 requests; the benchmark is the 300,000 after them.
- **Open-loop replay.** Each request has a due time fixed in advance and latency is
  counted from that time, so a slow server cannot make itself look better by slowing the
  load down.
- **Baselines that are hard to beat.** Redis LRU, Redis LFU, second-hit, and a tuned
  frequency rule. The frequency rule, not LRU, is what the model is compared with.
- Three runs per arm, spread reported, first 20 % of each run discarded as warm-up.

## What changed from the first plan

| Planned | Built | Why |
|---|---|---|
| History in Redis via Lua | History in the proxy | History in the cache is evicted by the cache |
| One Redis, two namespaces | One Redis per arm | Shared memory limit makes arms evict each other |
| LRU as the only baseline | LRU, LFU, second-hit, tuned sketch | Beating LRU alone proves little |
| Features in Python and Java | One Java extractor | No train/serve mismatch |
| Wall-clock features | Request-count features | Replay speed differs from real time |
| Postgres behind the origin | Responses derived from the request | A database added a moving part and no information |
| k6 for load | Java replayer and session driver | Ordered open-loop replay of a trace; shares the generator with the trainer |
| JMH for scoring cost | Timing loop first, JMH later | The loop answered the budget question; JMH was added to measure the tail properly |
| Cache sized in body bytes | Redis's real per-key memory charged in the simulator | Live warm runs fell short of the prediction by the cost of Redis's bookkeeping |

## Bugs that only real runs found

Unit tests passed before each of these was found:

1. The 50 ms Redis budget also applied to opening the connection, so the first request
   after start-up failed and Redis was skipped for a second.
2. One slow Redis call made the proxy back off for a second. It now takes three in a row.
3. All Redis commands shared one connection, so one large write delayed every lookup
   queued behind it. Reads and writes now use separate small pools.
4. The replayer opened a connection per request when given a virtual-thread executor, and
   a full-rate start against a cold server overflowed its accept queue.
5. The session driver closed its HTTP client before the last sessions had finished, which
   looked like 1 % failed requests.
6. Content types were numbered in order of first appearance in a trace file, so a second
   day's file numbered them differently from the day the model was trained on. Found
   when measuring staleness. The tools now use one fixed order, and the model reads
   content type as one 0/1 column per type instead of a single number.
