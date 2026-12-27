// ACTIVITY · COINS · MINED · ADDRESSES under RECEIVE and SEND (Kilowallet 1.7.5's WalletTabs), in this web's style:
// the movements, every coin, mined rewards still maturing (n of M confirmations, the share and a bar where the part
// still to go always shows, nearest or farthest first) and every address in derivation order with unused ones at
// the end. ACTIVITY, COINS and MINED carry their count. Amounts follow the balance's sats/BTC switch (balAmount).
'use strict';

const WT_TABS = ['ACTIVITY', 'COINS', 'MINED', 'ADDRESSES'];
const WT_PAGE = 50;

/** The tab on screen, kept per wallet in this browser; ACTIVITY first. */
function wtTab() { const v = safeGet('kw.wtab.' + S.view); return WT_TABS.includes(v) ? v : 'ACTIVITY'; }
function wtSetTab(v) { safeSet('kw.wtab.' + S.view, v === 'ACTIVITY' ? null : v); S.wtShown = {}; render(); }

/** A badge's count: up to 999 as it is, then 1.2k, 12k, 1.2M (floored), with the language's decimal separator. */
function compactCount(n) {
  if (n < 1000) return String(Math.max(0, n));
  const short = (unit, suf) => { const tenths = Math.floor(n * 10 / unit); return tenths < 100 && tenths % 10 ? `${Math.floor(tenths / 10)}${decimalComma() ? ',' : '.'}${tenths % 10}${suf}` : `${Math.floor(tenths / 10)}${suf}`; };
  return n < 1e6 ? short(1000, 'k') : short(1e6, 'M');
}

/**
 * A mined reward's way to being spendable: as the app counts it, M from the block it was mined in; the node's
 * wallet frees it one block later than the app's first tip (unlockHeight), so the confirmations stop at M.
 */
function wtMaturity(c, tip) {
  const needed = c.needed || Math.max(1, (c.unlockHeight || 0) - (c.height || 0));
  const conf = Math.min(needed, Math.max(0, c.confirmations || 0));
  // Blocks to go until the node's wallet frees it (its unlockHeight), when the tip is known.
  const left = tip > 0 && c.unlockHeight ? Math.max(0, c.unlockHeight - tip) : Math.max(0, needed - conf);
  const mature = left === 0;
  const fraction = needed ? conf / needed : 1;
  // Never drawn full before it can be spent (at most 97 %), never empty once it has a confirmation (2 %).
  const fill = mature ? 1 : conf <= 0 ? 0 : Math.min(0.97, Math.max(0.02, fraction));
  const pct = mature ? 100 : Math.min(99.9, Math.floor(conf * 1000 / needed) / 10);
  return { needed, conf, left, mature, fill, pct: (decimalComma() ? pct.toFixed(1).replace('.', ',') : pct.toFixed(1)) + ' %' };
}

function wtMore(left, accent, key) {
  if (left <= 0) return null;
  return tbtn(R(tr('show {0} more of {1}').replace('{0}', Math.min(WT_PAGE, left)).replace('{1}', left)), accent,
    () => { S.wtShown[key] = (S.wtShown[key] || WT_PAGE) + WT_PAGE; render(); }, 'bs', { style: { alignSelf: 'flex-start' } });
}
const wtShown = key => (S.wtShown = S.wtShown || {})[key] || WT_PAGE;

/** The tab row: names underlined in the accent when chosen, counts in a bold badge under the name. */
function wtRow(tab, counts, accent) {
  return h('div', { class: 'wtabs' }, WT_TABS.map(k => {
    const on = k === tab, n = counts[k] || 0;
    return h('div', { class: 'wtab' + (on ? ' on' : ''), style: { '--a': accent }, onclick: () => wtSetTab(k) },
      h('div', { class: 'wtname' }, k),
      h('div', { class: 'wtbadge-room' }, n > 0 ? h('span', { class: 'wtbadge' + (k === 'MINED' ? ' warn' : on ? ' on' : '') }, R(compactCount(n))) : null),
      h('div', { class: 'wtline' }));
  }));
}

function walletTabs(w, accent) {
  const tab = wtTab();
  const counts = { ACTIVITY: (w.transactions || []).length, COINS: (w.coins || []).length, MINED: ((w.maturing && w.maturing.coins) || []).length };
  const body = tab === 'COINS' ? wtCoins(w, accent) : tab === 'MINED' ? wtMined(w, accent) : tab === 'ADDRESSES' ? wtAddresses(w, accent) : wtActivity(w, accent);
  return panel(accent, wtRow(tab, counts, accent), spacer(10), body);
}

// ------------------------------------------------------------------ ACTIVITY

function wtActivity(w, accent) {
  const txs = w.transactions || [];
  if (!txs.length) return explain('No movements yet.');
  const site = explorer().replace(/^https?:\/\//, '');
  const shown = wtShown('ACTIVITY');
  const rows = txs.slice(0, shown).map(tx => {
    const pending = !tx.confirmations;
    const right = pending ? col('ae', t('in mempool · 0 conf', 'bs c-warn'), isHot() ? row('', tbtn('⚡ speed up', accent, e => { e.stopPropagation(); bumpDialog(tx, tx.net > 0 ? 'cpfp' : 'rbf', accent); }, 'bs'),
      tx.net <= 0 ? tbtn('✕ cancel', COLORS.warn, e => { e.stopPropagation(); bumpDialog(tx, 'cancel', accent); }, 'bs') : null) : null)
      : t(`${tx.confirmations} conf` + (tx.confirmations >= 6 ? '  ✓' : ''), 'bs', { style: { color: tx.confirmations >= 6 ? COLORS.good : COLORS.soft } });
    // Each movement its own small card, with ↙ in / ↗ out (Kilowallet 1.7.7).
    const r = row('rowtap item gap10', h('div', { class: 'dirb ' + (tx.net >= 0 ? 'in' : 'out') }, R(tx.net >= 0 ? '↙' : '↗')), weight(
      t(R(street(movementAmount(tx, true))), 'bm', { style: { color: tx.net >= 0 ? COLORS.good : COLORS.main } }),
      t(street(`(left: ${balAmount(tx.left)})`), 'bs c-soft'),
      t(R(tx.txid.slice(0, 8) + '…' + tx.txid.slice(-6)), 'bs c-faint mono')), right).also(() => txDetail(tx, accent));
    return r;
  });
  return [t(`tap a movement for its details: copy the txid or open it on ${site}`, 'bs c-faint'), spacer(4), rows, wtMore(txs.length - shown, accent, 'ACTIVITY')];
}

// ------------------------------------------------------------------ COINS

const wtConfText = n => n === 0 ? 'in mempool · 0 conf' : `${n} conf` + (n >= 6 ? '  ✓' : '');
const wtKind = c => c.change ? 'change' : 'receive';

function wtCoinDialog(c, accent) {
  txDetail(null, accent, `${c.path} · ${wtKind(c)} · ` + street(balAmount(c.value)), {
    kind: 'address', id: c.address, extra: [t(R(street(balAmount(c.value)) + ' · ' + tr(wtConfText(c.confirmations)) + ` · ${c.outpoint.slice(0, 8)}…:${c.outpoint.split(':')[1]}`), 'bs c-soft'),
      c.mixed ? t('🌀 mixed', 'bs c-good') : null, c.inRound ? t('in a pool waiting for people: sending it leaves that pool', 'bs c-warn') : null, c.held ? t(stuckLine(c.held.from), 'bs c-warn') : null, c.held && isHot() && Date.now() / 1000 >= c.held.from ? tbtn('SPEND IT', COLORS.warn, e => { e.stopPropagation(); spendStuckCoin(c); }, 'ls', { style: { padding: '0', alignSelf: 'flex-start' } }) : null] });
}

/**
 * COINS (1.7.6): the coins of one address together (a pool's payout address gets one per block), as the addresses with
 * balance showed them. Coins newest first (fewest confirmations); groups in the order of their newest coin.
 */
function wtCoinGroups(coins) {
  const sorted = coins.slice().sort((a, b) => a.confirmations - b.confirmations || (a.path || '').localeCompare(b.path || '') || a.outpoint.localeCompare(b.outpoint));
  const groups = new Map();
  for (const c of sorted) { if (!groups.has(c.address)) groups.set(c.address, []); groups.get(c.address).push(c); }
  return [...groups.entries()];
}

function wtFolded() { try { return new Set(JSON.parse(sessionStorage.getItem('kw.coinsOpen') || '[]')); } catch { return new Set(); } }
function wtToggle(addr) {
  const s = wtFolded(); s.has(addr) ? s.delete(addr) : s.add(addr);
  try { sessionStorage.setItem('kw.coinsOpen', JSON.stringify([...s])); } catch {}
  render();
}

function wtCoinRow(c, accent, inner) {
  const r = row('rowtap item', weight(inner ? t(R(`${c.outpoint.slice(0, 8)}…:${c.outpoint.split(':')[1]}`), 'bs c-soft')
      : [t(R(shortAddress(c.address)), 'bm c-main'), t(R(`${c.path}  ·  ${tr(wtKind(c))}`), 'bs c-faint')],
    c.mixed ? t('🌀 mixed', 'bs c-good') : null, c.inRound ? t('in a pool waiting for people: sending it leaves that pool', 'bs c-warn') : null, c.held ? t(stuckLine(c.held.from), 'bs c-warn') : null, c.held && isHot() && Date.now() / 1000 >= c.held.from ? tbtn('SPEND IT', COLORS.warn, e => { e.stopPropagation(); spendStuckCoin(c); }, 'ls', { style: { padding: '0', alignSelf: 'flex-start' } }) : null),
    col('ae', t(R(street(balAmount(c.value))), 'bm b', { style: { color: accent } }),
      t(wtConfText(c.confirmations), 'bs', { style: { color: c.confirmations === 0 ? COLORS.warn : c.confirmations >= 6 ? COLORS.good : COLORS.soft } }))).also(() => wtCoinDialog(c, accent));
  if (inner) r.style.marginLeft = '16px';
  return r;
}

function wtCoins(w, accent) {
  const coins = w.coins || [];
  if (!coins.length) return explain('No coins yet. Each payment you receive is a coin; it shows here with its address and confirmations.');
  const groups = wtCoinGroups(coins);
  const open = wtFolded();
  const shown = wtShown('COINS');
  const rows = [];
  groups.slice(0, shown).forEach(([addr, cs]) => {
    if (cs.length === 1) { rows.push(wtCoinRow(cs[0], accent, false)); return; }
    const isOpen = open.has(addr);
    const lo = cs[0].confirmations, hi = cs[cs.length - 1].confirmations;
    const total = cs.reduce((a, c) => a + c.value, 0);
    const r = row('rowtap item', weight(t(R(shortAddress(addr)), 'bm c-main'), t(R(`${cs[0].path}  ·  ${tr(wtKind(cs[0]))}`), 'bs c-faint'),
      cs.some(c => c.mixed) ? t('🌀 mixed', 'bs c-good') : null, cs.some(c => c.inRound) ? t('in a pool waiting for people: sending it leaves that pool', 'bs c-warn') : null, cs.some(c => c.held) ? t(stuckLine(cs.find(c => c.held).held.from), 'bs c-warn') : null,
      t((isOpen ? '▾ ' : '▸ ') + `${cs.length} coins`, 'bs', { style: { color: accent, padding: '2px 0' } })),
      col('ae', t(R(street(balAmount(total))), 'bm b', { style: { color: accent } }),
        t(R(lo === hi ? tr(wtConfText(lo)) : `${lo}–${hi} conf`), 'bs', { style: { color: lo === 0 ? COLORS.warn : lo >= 6 ? COLORS.good : COLORS.soft } }))).also(() => wtToggle(addr));
    rows.push(r);
    if (isOpen) cs.forEach(c => rows.push(wtCoinRow(c, accent, true)));
  });
  return [t(R(tr('{0} coins · tap one to copy its address or open it on the explorer').replace('{0}', coins.length)), 'bs c-faint'), spacer(4), rows, wtMore(groups.length - shown, accent, 'COINS')];
}

// ------------------------------------------------------------------ MINED

function wtMined(w, accent) {
  const m = w.maturing;
  const list = (m && m.coins) || [];
  if (!list.length) return explain('No mined rewards maturing. A reward of a block mined to this wallet shows here, with its confirmations, until it can be spent.');
  const day = s => new Date(s * 1000).toISOString().slice(0, 10);
  const far = safeGet('kw.minedFar') === '1';
  const coins = list.slice().sort((a, b) => far ? b.unlockHeight - a.unlockHeight : a.unlockHeight - b.unlockHeight);
  const first = list.reduce((x, c) => c.unlockHeight < x.unlockHeight ? c : x, list[0]), last = list.reduce((x, c) => c.unlockHeight > x.unlockHeight ? c : x, list[0]);
  const total = list.reduce((a, c) => a + c.value, 0);
  const shown = wtShown('MINED');
  const rows = coins.slice(0, shown).map(c => {
    const q = wtMaturity(c, m.tip), done = q.mature ? COLORS.good : COLORS.warn;
    const bar = h('div', { class: 'wtbar' }, h('div', { style: { width: (q.fill * 100).toFixed(2) + '%', background: done } }));
    return col('rowtap wtmined',
      row('gap8', t(R(street(balAmount(c.value))), 'bm b grow', { style: { color: accent } }), t(`${q.conf} of ${q.needed} confirmations`, 'bs c-soft')),
      row('gap8', bar, t(R(q.pct), 'bs', { style: { color: done } })),
      t(q.mature ? 'spendable now' : `spendable from block ${c.unlockHeight} (~${day(c.unlockTime)}) · ${q.left} blocks to go`, 'bs', { style: { color: done } }))
      .also(() => txDetail(null, accent, `mined reward · output ${c.vout} · ${q.conf} of ${q.needed} confirmations`, { kind: 'tx', id: c.txid,
        extra: [t(R(street(balAmount(c.value))), 'bm c-main'), t(`spendable from block ${c.unlockHeight} (~${day(c.unlockTime)})`, 'bs c-warn')] }));
  });
  return [t(R(street(tr('{0} maturing · {1}').replace('{0}', list.length).replace('{1}', balAmount(total)))), 'bs c-warn'),
    t(`next unlocks at block ${first.unlockHeight} (~${day(first.unlockTime)}) · last at block ${last.unlockHeight} (~${day(last.unlockTime)})`, 'bs c-soft'),
    explain('A mined reward can be spent only after enough confirmations, counted from its own block. Tap one for its transaction.'),
    tbtn(R('⇅ ' + tr(far ? 'farthest first' : 'nearest first')), accent, () => { safeSet('kw.minedFar', far ? null : '1'); S.wtShown = {}; render(); }, 'bs b', { style: { alignSelf: 'flex-start' } }),
    rows, wtMore(coins.length - shown, accent, 'MINED')];
}

// ------------------------------------------------------------------ ADDRESSES

function wtAddresses(w, accent) {
  const key = S.view + '/' + (w.height || 0) + '/' + (w.coins || []).length + '/' + (w.transactions || []).length + '/' + (safeGet('kw.recvTr') === '1');
  if (!S.addrBook || S.addrBook.key !== key) {
    S.addrBook = { key };
    api('addresses', { taproot: isHot() && safeGet('kw.recvTr') === '1' })
      .then(d => { if (S.addrBook && S.addrBook.key === key) { S.addrBook = { key, data: d }; render(); } })
      .catch(e => { if (S.addrBook && S.addrBook.key === key) { S.addrBook = { key, error: e.message }; render(); } });
  }
  const book = S.addrBook;
  if (book.error) return t(R(book.error), 'bs c-bad');
  if (!book.data) return t('deriving your addresses…', 'bs c-faint');
  const d = book.data, list = d.addresses || [];
  const byAddr = new Map(); for (const c of w.coins || []) { if (!byAddr.has(c.address)) byAddr.set(c.address, []); byAddr.get(c.address).push(c); }
  const state = (a, short) => a.kind === 'funded' ? (short ? 'used · has balance' : 'used · ' + street(balAmount(a.balance))) : a.kind === 'used' ? 'used · empty now' : 'unused';
  const shown = wtShown('ADDRESSES');
  const out = [t(R(tr('{0} used · {1} with balance · {2} unused at the end').replace('{0}', d.used).replace('{1}', d.funded).replace('{2}', d.fresh)), 'bs c-soft'),
    explain('In derivation order. Tap an address to copy it or open it on the explorer.'), spacer(4)];
  let lastHead = null;
  list.slice(0, shown).forEach(a => {
    const head = a.kind === 'fresh' ? 'unused · to receive on' : (a.taproot ? 'Taproot · ' : '') + (a.branch === 0 ? 'receive' : 'change');
    if (head !== lastHead) { out.push(spacer(4), label(head, COLORS.soft)); lastHead = head; }
    const cs = byAddr.get(a.address) || [];
    const color = a.kind === 'fresh' ? COLORS.good : a.kind === 'funded' ? accent : COLORS.faint;
    const r = row('rowtap item', weight(t(R(shortAddress(a.address)), 'bm', { style: { color: a.kind === 'funded' || a.kind === 'fresh' ? COLORS.main : COLORS.soft } }),
      t(R(`#${a.index} · ` + tr(state(a, true))), 'bs', { style: { color } })),
      t(R(a.kind === 'funded' ? street(balAmount(a.balance)) : '—'), a.kind === 'funded' ? 'bm b' : 'bm c-faint', { style: a.kind === 'funded' ? { color: accent } : null }))
      .also(() => txDetail(null, accent, `${a.path} · ${a.branch === 0 ? 'receive' : 'change'} · ` + state(a, false), { kind: 'address', id: a.address,
        extra: cs.map(c => t(R(street(balAmount(c.value)) + ' · ' + tr(wtConfText(c.confirmations)) + ` · ${c.outpoint.slice(0, 8)}…:${c.outpoint.split(':')[1]}`), 'bs c-soft')) }));

    out.push(r);
    // An address with several coins opens to them (1.7.6), as in COINS.
    if (a.kind === 'funded' && cs.length > 1) {
      const isOpen = wtFolded().has(a.address);
      out.push(t((isOpen ? '▾ ' : '▸ ') + `${cs.length} coins`, 'bs rowtap', { style: { color: accent, padding: '0 0 4px' }, onclick: () => wtToggle(a.address) }));
      if (isOpen) wtCoinGroups(cs).forEach(([, l]) => l.forEach(c => out.push(wtCoinRow(c, accent, true))));
    }
  });
  out.push(wtMore(list.length - shown, accent, 'ADDRESSES'));
  return out;
}
