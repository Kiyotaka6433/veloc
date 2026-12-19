# When caching less gives more hits

Most caches have one rule for what to store: everything. If it was a miss, fetch it, store it, and let LRU throw out
something old. I replayed real Wikimedia image traffic against Redis to see how good that rule is. On a small cache, it is
poor: refusing to store most things answered half as many requests again from the cache, with 8 % of the writes.

[Try it in your browser](https://kiyotaka6433.github.io/veloc/demo/): change the traffic and watch either side win.

## The problem is the object nobody asks for twice

In the slice of traffic I used, 43 % of requests were for objects that were requested exactly once. A crawler walking
through old pages does this, and so does a long tail of readers.

Storing such an object never pays. It also costs something: in a full cache it pushes out another object, which may have
been about to be requested again. LRU can't help, because it only chooses what to throw *out*. The newest arrival looks like
the most valuable thing in the cache, even if it is worthless.

So the interesting question is not what to evict. It is what to let in.

## A rule with one counter

The simplest fix is to store an object only when it is requested a second time. The first request is served and noted, not
stored. The one-off objects never get in.

Two improvements help:

- **Count requests instead of remembering one bit,** and halve all counters now and then so that old fame fades. A
  count-min sketch does this in a couple of megabytes for millions of keys.
- **Take size into account.** One 300 KB image takes the room of a hundred 3 KB ones. So the count is multiplied by
  `(average size / size)^α`, and the object is stored if the result reaches a threshold.

Then I trained a small model (LightGBM, 16 inputs such as how often and how recently an object was requested) to predict
future hits, and used its prediction in place of the count.

## The numbers

Same 300,000 requests, same 33.6 MB of real Redis 7.4, starting empty, three runs each. Neither the rule's settings nor
the model had seen these requests.

| What gets stored | Answered from cache | Writes to Redis |
|---|---|---|
| Everything, evict by LRU | 12.7 % | 261,752 |
| Everything, evict by LFU | 14.4 % | 257,790 |
| Frequency rule with size | 19.3 % | 20,175 |
| Learned model | 22.6 % | 53,036 |

The choosy caches had not even filled up by the end. Starting from a full cache instead, with the settings tuned once more
(see below), the rule reached 27.4 % and the model 29.4 %.

Two things to notice. Changing *eviction* from LRU to LFU gained under 2 points. Changing *admission* gained 6.6.
And most of the gain comes from one counter per object; the model adds a little on top.

## Where it loses

I would not trust an article about caching that only had wins, so here are the losses.

**A large cache.** On another Wikimedia trace, the rule beat LRU by 4.5 points when the cache held 1 % of the data, and
lost by 11 points when it held 50 %. With plenty of room there is nothing to protect, and each rejected first request is
simply a lost hit.

**Traffic where things come back.** On a Twitter key-value trace only 5 % of requests were for one-off objects. There the
frequency rule lost 1.5 points to LRU, and a model trained on that trace gained 0.4, less than switching Redis to LFU does.

**Bytes.** The rule prefers small objects. If you pay for traffic by the byte, watch the byte hit ratio, not only the
hit ratio: in the cold test it fell from 5.3 % to 3.2 %.

So before anything else, measure one number: the share of your requests that are for objects requested only once. If it
is small, keep LRU.

## The bug in my simulator

I wrote a simulator first, because replaying traffic against Redis takes 43 minutes per run. From an empty cache it was
right to within 0.3 points for both choosy caches. With a full cache, it was suddenly 2 to 4 points too optimistic.

The simulator counted the bytes of each object. Redis counts more: about 145 bytes of bookkeeping for every key, and each
value is rounded up to the next size its memory allocator offers. A 60-byte object really costs about 225 bytes. My model
liked small objects, so it paid that price nearly twice as often as the rule did.

Once the simulator charged the real cost, it was right to within 0.4 points again. Tuning against the corrected simulator
also gave better settings, worth 0.8 points for the rule and 1.3 for the model on real Redis.

If you size a Redis cache for many small values, do this sum first. The overhead may be larger than your data.

## Try it

The proxy, the simulator, the benchmark and all raw results are at
[github.com/Kiyotaka6433/veloc](https://github.com/Kiyotaka6433/veloc). It is Java 25 with Spring Boot, everything was
measured on one laptop, and [the results page](https://github.com/Kiyotaka6433/veloc/blob/main/docs/results.md) lists what
was not tested.

If you run a cache in production, I would like to know your share of one-off requests.
