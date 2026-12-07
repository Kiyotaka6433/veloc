"""Converts the start of a Twitter cache trace (Twemcache, OSDI 2020) into the five-column
layout of the Wikimedia upload trace, so that every tool in this repository reads it as is.

    curl -sL <url>/cluster52.sort.zst | python -I bench/twitter_to_tsv.py data/twitter-c52.gz 25000000

Input rows: timestamp, anonymized key, key size, value size, client id, operation, TTL.
Output rows: relative_unix, hashed key, type, size, 0.

- Only reads (get, gets) become requests. Writes (set, add, cas, ...) only teach the
  converter an object's size.
- Size = key size + value size. A read that missed in Twitter's own cache reports value
  size 0; it gets the key's last known value size. A read of a key never seen with a value
  is dropped (counted at the end), since its size is unknown.
- Type: the key's namespace, its part before the second ':' ("q:q", "yDqF:3q"). The nine
  namespaces most read in the first 1,000,000 output rows become ns1..ns9 (pass
  --route-classes ns1,...,ns9 to the tools), every other one is "other".
- Keys are hashed to signed 64-bit integers (BLAKE2b, 8 bytes).

Stops after the requested number of output rows. Reading stops there too, so curl is cut
off early and only the start of the file is downloaded.
"""
import collections
import gzip
import hashlib
import io
import sys

import zstandard

out_path, limit = sys.argv[1], int(sys.argv[2])
SAMPLE = 1_000_000

stdin = zstandard.ZstdDecompressor().stream_reader(sys.stdin.buffer)
lines = io.TextIOWrapper(stdin, encoding="utf-8", errors="replace")

value_size = {}
rows = []            # first SAMPLE rows, held until the namespace order is known
ns_rank = None
written = dropped = bad = 0
out = gzip.open(out_path, "wt", encoding="utf-8", compresslevel=3)
out.write("relative_unix\thashed_path_query\timage_type\tresponse_size\ttime_firstbyte\n")


def namespace(key):
    parts = key.split(":", 2)
    return ":".join(parts[:2]) if len(parts) > 2 else "(none)"


def emit(ts, h, ns, size):
    t = ns_rank.get(ns, "other")
    out.write(f"{ts}\t{h}\t{t}\t{size}\t0\n")


for line in lines:
    f = line.rstrip("\n").split(",")
    if len(f) != 7:
        bad += 1
        continue
    try:
        ts, key, ksize, vsize, op = int(f[0]), f[1], int(f[2]), int(f[3]), f[5]
    except ValueError:
        bad += 1
        continue
    if vsize > 0:
        value_size[key] = vsize
    if op not in ("get", "gets"):
        continue
    v = vsize if vsize > 0 else value_size.get(key, 0)
    if v <= 0:
        dropped += 1
        continue
    h = int.from_bytes(hashlib.blake2b(key.encode(), digest_size=8).digest(), "little", signed=True)
    row = (ts, h, namespace(key), ksize + v)
    if ns_rank is None:
        rows.append(row)
        if len(rows) == SAMPLE or len(rows) == limit:
            top = collections.Counter(r[2] for r in rows).most_common(9)
            ns_rank = {ns: f"ns{i + 1}" for i, (ns, _) in enumerate(top)}
            for r in rows:
                emit(*r)
            written = len(rows)
            rows = None
    else:
        emit(*row)
        written += 1
    if written >= limit:
        break

if rows:  # input ended before the sample filled
    top = collections.Counter(r[2] for r in rows).most_common(9)
    ns_rank = {ns: f"ns{i + 1}" for i, (ns, _) in enumerate(top)}
    for r in rows:
        emit(*r)
    written = len(rows)
out.close()
print(f"wrote {written:,} reads to {out_path}; dropped {dropped:,} reads of unknown size, {bad:,} bad lines")
print("namespaces:", {v: k for k, v in ns_rank.items()})
