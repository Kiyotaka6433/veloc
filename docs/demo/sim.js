// The simulation behind the page. Objects all have the same size, so this shows the frequency part of the rule only;
// the real proxy also weighs size. Counts are exact here, where the proxy keeps an approximate sketch.
(function (root) {
  const CATALOGUE = 50000, REQUESTS = 300000, WINDOW = 5000;

  function random(seed) {                       // mulberry32: the same settings always give the same traffic
    return () => {
      seed = (seed + 0x6D2B79F5) | 0;
      let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
      t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
  }

  /** Object numbers: 0..CATALOGUE-1 come back, with Zipf popularity; larger numbers are requested once each. */
  function traffic({ oneOffs, skew, requests = REQUESTS }) {
    const next = random(42), cumulative = new Float64Array(CATALOGUE), out = new Uint32Array(requests);
    let sum = 0, fresh = CATALOGUE;
    for (let i = 0; i < CATALOGUE; i++) cumulative[i] = sum += 1 / Math.pow(i + 1, skew);
    for (let n = 0; n < requests; n++) {
      if (next() < oneOffs) { out[n] = fresh++; continue; }
      const x = next() * sum;
      let lo = 0, hi = CATALOGUE - 1;
      while (lo < hi) { const mid = (lo + hi) >> 1; if (cumulative[mid] < x) lo = mid + 1; else hi = mid; }
      out[n] = lo;
    }
    return out;
  }

  /** An LRU cache of `capacity` objects that stores a miss only if the object was requested `threshold` times lately. */
  function simulate(requests, capacity, threshold) {
    const cache = new Map(), counts = new Map(), halveEvery = Math.max(100000, capacity * 16);
    const windows = [];
    let hits = 0, writes = 0, inWindow = 0;
    for (let n = 0; n < requests.length; n++) {
      const key = requests[n];
      let count = 1;
      if (threshold > 1) {
        count = Math.min(15, (counts.get(key) || 0) + 1);
        counts.set(key, count);
        if ((n + 1) % halveEvery === 0)
          for (const [k, v] of counts) { if (v > 1) counts.set(k, v >> 1); else counts.delete(k); }
      }
      if (cache.delete(key)) { cache.set(key, 1); hits++; inWindow++; }
      else if (count >= threshold) {
        cache.set(key, 1); writes++;
        if (cache.size > capacity) cache.delete(cache.keys().next().value);
      }
      if ((n + 1) % WINDOW === 0) { windows.push(inWindow / WINDOW); inWindow = 0; }
    }
    return { hitRatio: hits / requests.length, writes, windows };
  }

  const api = { traffic, simulate, CATALOGUE, REQUESTS, WINDOW };
  if (typeof module !== "undefined") module.exports = api; else root.Sim = api;
})(this);
