// node docs/demo/sim.test.js
const assert = require("assert");
const { traffic, simulate } = require("./sim.js");

// by hand: capacity 2, LRU. 1 2 1 3 2 1 -> hits: the second 1 only (3 evicts 2, 2 evicts 1, 1 evicts 3)
assert.deepStrictEqual([simulate([1, 2, 1, 3, 2, 1], 2, 1)].map(r => [r.hitRatio * 6, r.writes])[0], [1, 5]);
// storing on the second request: 1 is stored at its second request and is still there at the end
assert.deepStrictEqual([simulate([1, 2, 1, 3, 2, 1], 2, 2)].map(r => [r.hitRatio * 6, r.writes])[0], [1, 2]);

const run = (cachePercent, oneOffs, skew) => {
  const requests = traffic({ oneOffs, skew });
  return [1, 2].map(threshold => simulate(requests, 500 * cachePercent, threshold));
};
for (const [name, settings] of Object.entries({
  "many one-offs, small cache": [4, 0.4, 0.8], "no one-offs, small cache": [4, 0, 0.8], "no one-offs, large cache": [60, 0, 0.8] })) {
  const started = Date.now(), [lru, rule] = run(...settings);
  console.log(name, (lru.hitRatio * 100).toFixed(1), (rule.hitRatio * 100).toFixed(1), lru.writes, rule.writes, Date.now() - started + " ms");
  assert(rule.writes < lru.writes);
}
const [lru, rule] = run(4, 0.4, 0.8), [bigLru, bigRule] = run(60, 0, 0.8);
assert(rule.hitRatio > lru.hitRatio + 0.03, "the rule wins when one-off objects flood a small cache");
assert(bigRule.hitRatio < bigLru.hitRatio, "and loses when the cache has room for nearly everything");
