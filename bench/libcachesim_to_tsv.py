"""Turns a public libCacheSim trace (oracleGeneral, zstd) into the five columns the tools read.

    curl -s https://cache-datasets.s3.amazonaws.com/cache_dataset_oracleGeneral/<trace>.oracleGeneral.zst \\
        | python bench/libcachesim_to_tsv.py data/unseen/<name>.gz 3000000

Reads standard input and stops after N requests, so only the start of a large trace is downloaded.
Needs `pip install zstandard`. Requests without a size are skipped.
"""
import gzip
import io
import struct
import sys

import zstandard

out, limit = sys.argv[1], int(sys.argv[2])
source = io.BufferedReader(zstandard.ZstdDecompressor().stream_reader(sys.stdin.buffer), 1 << 20)
row = struct.Struct("<IQIq")  # time, object id, size, next access
written, start, now = 0, None, 0
with gzip.open(out, "wt", compresslevel=1, newline="\n") as f:
    f.write("relative_unix\thashed_path_query\timage_type\tresponse_size\ttime_firstbyte\n")
    while written < limit:
        block = source.read(row.size * 4096)
        if len(block) < row.size:
            break
        for now, key, size, _ in row.iter_unpack(block[:len(block) // row.size * row.size]):
            start = now if start is None else start
            if size == 0:
                continue
            f.write(f"{now - start}\t{key - (1 << 64) if key >= 1 << 63 else key}\tother\t{size}\t0\n")
            written += 1
            if written >= limit:
                break
print(f"{out}: {written} requests over {now - (start if start is not None else now)} s")
