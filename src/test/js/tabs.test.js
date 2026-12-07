// node src/test/js/tabs.test.js: the web tabs' pure helpers (badge counts, MINED's maturity), with stubs for the page.
'use strict';
const fs = require('fs'), path = require('path'), assert = require('assert');
let comma = false;
const ctx = { decimalComma: () => comma, safeGet: () => null, safeSet: () => {}, S: {}, render: () => {} };
const src = fs.readFileSync(path.join(__dirname, '../../main/resources/web/tabs.js'), 'utf8');
const f = new Function(...Object.keys(ctx), src + '\nreturn { compactCount, wtMaturity, wtCoinGroups };');
const { compactCount, wtMaturity, wtCoinGroups } = f(...Object.values(ctx));

assert.strictEqual(compactCount(0), '0'); assert.strictEqual(compactCount(380), '380'); assert.strictEqual(compactCount(999), '999');
assert.strictEqual(compactCount(1000), '1k'); assert.strictEqual(compactCount(1234), '1.2k'); assert.strictEqual(compactCount(9999), '9.9k');
assert.strictEqual(compactCount(12345), '12k'); assert.strictEqual(compactCount(1234567), '1.2M');
comma = true; assert.strictEqual(compactCount(1299), '1,2k'); comma = false;

// As the server sends them: unlockHeight = height + M (the node frees it there), confirmations from the tip.
const tip = 985200;
const coin = h => { const M = h >= 979919 ? 25920 : h >= 973440 ? 6480 : 100; return { height: h, needed: M, unlockHeight: h + M, confirmations: tip - h + 1 }; };
const near = wtMaturity(coin(978728), tip);
assert.strictEqual(near.conf, 6473); assert.strictEqual(near.needed, 6480); assert.strictEqual(near.left, 8);
assert.ok(near.fill <= 0.97 && !near.mature); assert.strictEqual(near.pct, '99.8 %');
const young = wtMaturity(coin(985100), tip);
assert.strictEqual(young.needed, 25920); assert.strictEqual(young.conf, 101); assert.ok(young.fill < 0.02 + 1e-9 && young.fill > 0);
const newest = wtMaturity(coin(tip), tip);
assert.strictEqual(newest.conf, 1); assert.strictEqual(newest.fill, 0.02); assert.strictEqual(newest.pct, '0.0 %');
// Depths differ: a list of rewards a block apart never draws them all full.
const fills = Array.from({ length: 380 }, (_, i) => wtMaturity(coin(978728 + i * 17), tip).fill);
assert.ok(Math.max(...fills) <= 0.97 && Math.min(...fills) < 0.2);
// At its unlock block it is spendable.
const done = wtMaturity({ height: 100, needed: 100, unlockHeight: 200, confirmations: 101 }, 200);
assert.ok(done.mature); assert.strictEqual(done.fill, 1); assert.strictEqual(done.pct, '100.0 %');
// COINS (1.7.6): the coins of one address together, groups by their newest coin, coins newest first.
const cn = (addr, conf, op) => ({ address: addr, confirmations: conf, outpoint: op + ':0', path: 'm/84\'/0\'/0\'/0/1', value: 1000 });
const g = wtCoinGroups([cn('pool', 120, 'a'), cn('one', 50, 'b'), cn('pool', 0, 'c'), cn('old', 300, 'd'), cn('pool', 60, 'e'), cn('old', 200, 'f')]);
assert.deepStrictEqual(g.map(x => x[0]), ['pool', 'one', 'old']);
assert.deepStrictEqual(g[0][1].map(c => c.outpoint), ['c:0', 'e:0', 'a:0']);
assert.deepStrictEqual(g[2][1].map(c => c.confirmations), [200, 300]);
assert.strictEqual(g.reduce((a, x) => a + x[1].length, 0), 6);
console.log('tabs.test.js OK');
