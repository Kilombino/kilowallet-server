// 🫙 JM: the Jam (JoinMarket) wallet, read-only, as the app's third wallet (JamScreen, Kilowallet 1.8.0): a jar
// picker (ALL JARS or one of the five) over ACTIVITY · COINS · MINED · ADDRESSES, and at the bottom 5 JARS ·
// EARNINGS · BONDS. Read from your own node by the server (JamWallet.kt); no key. The jars' names are JoinMarket's
// own and never translated (R()).
'use strict';

const JM = { st: null, jar: null, bottom: 'JARS', settings: false };
const JARS = ['Apricot', 'Blueberry', 'Cherry', 'Date', 'Elderberry'];

/** The JM screen under the top bar ([top]: spacer and the bar, from walletScreen). */
function jamScreen(top) {
  const a = COLORS.jam;
  const parts = top.slice();
  // ↻ next to ⚙, as the app's JamScreen.
  const bar = parts[1];
  if (bar && bar.children && bar.children.length > 1) bar.insertBefore(tbtn(R('↻'), COLORS.soft, () => jamRefresh(), 'tm', { style: { padding: '8px 6px', fontSize: '18px' } }), bar.children[1]);
  const j = JM.st;
  if (S.showSettings) { parts.push(jamSettings(a), spacer(30)); return h('div', { class: 'screen', style: { '--a': a } }, parts); }
  // Read-only, and obviously so.
  parts.push(h('div', { class: 'row gap10 jamro' }, t(R('👁'), 'tm'),
    col('', t('JOINMARKET · READ-ONLY', 'ls', { style: { color: a } }),
      t('This wallet has no keys. To spend, use Jam.', 'bs c-soft'))));
  parts.push(jamStatus(j, a));
  if (!j || j.error || j.importing || !j.imported) { parts.push(spacer(30)); return h('div', { class: 'screen', style: { '--a': a } }, parts); }
  // As the hot wallet (1.8.0): ACTIVITY · COINS · MINED · ADDRESSES for the jar picked (or all of them), and at the
  // bottom 5 JARS · EARNINGS · BONDS.
  parts.push(jamAlertsPanel(j, a), jamTotal(j, a), jamTabs(j, a), jamBottom(j, a), spacer(30));
  return h('div', { class: 'screen', style: { '--a': a } }, parts);
}

async function jamRefresh() {
  try { JM.st = await api('jam'); S.nextAt = Date.now() + REFRESH * 1000; } catch (e) { toast(e.message); }
  render();
}

/** How the look is going (ScanStatus), as the BTC wallet's. */
function jamStatus(j, a) {
  if (!j) return panel(a, row('gap10', dot(a, true), t('connecting to your node', 'bm', { style: { color: a } })));
  if (j.error) return panel(a, t('could not complete', 'bm c-bad'), spacer(4), explain(j.error),
    tbtn('retry', a, () => jamRefresh(), 'bs', { style: { alignSelf: 'flex-start' } }));
  if (j.importing) return panel(a, row('gap10', dot(a, true), col('', t('reading your history', 'bm', { style: { color: a } }),
    explain("The node is looking through the chain for this wallet's coins and movements. It can take from a minute to a while; this page updates by itself."))));
  return panel(a, row('gap10', dot(COLORS.good, false), t('scan complete', 'bm c-good')),
    spacer(6), t(R(tr('server: ') + tr('your node')), 'bs c-soft'),
    t(R(tr('node wallet: ') + (j.node || '')), 'bs c-faint'),
    t(R(`height ${j.height || 0}`), 'bs c-faint'));
}

/** A bond that needs looking at, at the top: the same alerts the server notifies (StartOS, Telegram). */
function jamAlertsPanel(j, a) {
  const due = (j.bonds || []).filter(b => b.alert);
  if (!due.length) return null;
  return panel(COLORS.warn, label('Fidelity bonds', COLORS.warn), spacer(4), due.map(b => {
    const v = b.value != null ? street(groupSats(b.value) + ' sats') : '';
    const text = b.alert === 'UNLOCKS_SOON' ? (b.days === 1 ? 'Fidelity bond unlocks tomorrow' : tr('Fidelity bond unlocks in {0} days').replace('{0}', b.days))
      : b.alert === 'UNLOCKED' ? 'Fidelity bond unlocked' : 'Fidelity bond no longer counts';
    return col('', t(text, 'bm', { style: { color: b.alert === 'VALUE_ZERO' ? COLORS.bad : COLORS.warn } }), t(R(v + ' · ' + b.date), 'bs c-soft'));
  }));
}

function jamTotal(j, a) {
  return panel(a, row('', label('JoinMarket wallet · total', a), h('div', { class: 'grow' }), streetEye()),
    spacer(6), t(R(street(groupSats(j.total) + ' sats')), 'hm c-main'),
    j.unconfirmed ? t(street(`${groupSats(j.unconfirmed)} sats in the mempool (0 conf)`), 'bs c-warn') : null,
    t(street(`in the jars: ${groupSats(j.total - j.bondTotal)} sats · in fidelity bonds: ${groupSats(j.bondTotal)} sats`), 'bs c-soft'));
}

/** A coin's details, the watch-only wallet's way: the txid to copy, the explorer, and what the coin is. */
function jamCoinDialog(c, a) {
  const what = c.bond ? t('🔒 Fidelity bond', 'bs', { style: { color: a } })
    : c.jar != null ? t(R(`${JARS[c.jar] || ''} · jar #${c.jar} · ` + tr(c.chainIndex === 0 ? 'receive' : 'change')), 'bs c-soft') : null;
  txDetail({ txid: c.txid, confirmations: c.confirmations }, a, c.pending ? 'in mempool · 0 confirmations' : tr(`confirmations: ${c.confirmations}`), {
    noBump: true,
    extra: [t(R(street(groupSats(c.value) + ' sats') + ' · ' + tr('output') + ' ' + c.vout), 'bm c-main'), what,
      t(R(c.address), 'bs c-soft brk mono'), t(R(c.path), 'bs c-faint mono')] });
}

// ------------------------------------------------------------------ the jar picker and the tabs (1.8.0)

const jamJarName = j => R(JARS[j] || '');
const jamAll = () => JM.jar == null;

/** ALL JARS or one of the five, by name; scrolls sideways on a narrow phone (JarPicker). */
function jamPicker(a) {
  const el = h('div', { class: 'jarpick', style: { '--a': a } }, [null, 0, 1, 2, 3, 4].map(j =>
    h('div', { class: 'jarpill' + (j === JM.jar ? ' on' : ''), onclick: () => { JM.jar = j; S.wtShown = {}; render(); } },
      j == null ? 'ALL JARS' : jamJarName(j))));
  // The picked jar stays in sight on a narrow phone.
  requestAnimationFrame(() => { const on = el.querySelector('.on'); if (on && on.offsetLeft + on.offsetWidth > el.clientWidth) el.scrollLeft = on.offsetLeft - 8; });
  return el;
}

/** The movements: the whole wallet's (what each did to it), or one jar's (what it did to that jar). */
function jamMovesOf(j) {
  const all = j.transactions || [];
  if (jamAll()) return all.map(m => ({ m, net: m.net }));
  const k = String(JM.jar);
  return all.filter(m => k in (m.jars || {})).map(m => ({ m, net: m.jars[k] }));
}
/** The coins: every one of the wallet (bonds too), or one jar's (its bonds have their own tab). */
function jamCoinsOf(j) {
  const all = j.coins || [];
  return jamAll() ? all : all.filter(c => c.jar === JM.jar && !c.bond);
}
function jamMinedOf(j) {
  const m = j.maturing;
  if (!m) return null;
  return Object.assign({}, m, { coins: (m.coins || []).filter(c => jamAll() || c.jar === JM.jar) });
}
/** Where a coin sits: its jar and branch, or the fidelity bond. */
function jamWhere(c) {
  return c.bond ? tr('🔒 fidelity bond') : (JARS[c.jar] || '') + ' · ' + tr(c.chainIndex === 0 ? 'receive' : 'change');
}
const jamConf = c => c.pending ? 'in mempool · 0 conf' : `${c.confirmations} conf` + (c.confirmations >= 6 ? '  ✓' : '');

function jamTabs(j, a) {
  const tab = wtTab();
  const moves = jamMovesOf(j), coins = jamCoinsOf(j), mined = jamMinedOf(j);
  const counts = { ACTIVITY: moves.length, COINS: coins.length, MINED: mined ? mined.coins.length : 0 };
  const body = tab === 'COINS' ? jamCoinsTab(j, coins, a) : tab === 'MINED' ? jamMinedTab(mined, a)
    : tab === 'ADDRESSES' ? jamAddressesTab(j, a) : jamActivity(j, moves, a);
  return panel(a, jamPicker(a), spacer(8), wtRow(tab, counts, a), spacer(10), body);
}

function jamActivity(j, moves, a) {
  if (!moves.length) return explain('No movements yet.');
  let left = jamAll() ? j.total : ((j.jars || [])[JM.jar] || {}).total || 0;
  const shown = wtShown('ACTIVITY');
  const rows = moves.slice(0, shown).map(({ m, net }) => {
    const pending = !m.confirmations;
    const r = row('rowtap item gap10', h('div', { class: 'dirb ' + (net >= 0 ? 'in' : 'out') }, R(net >= 0 ? '↙' : '↗')), weight(
      t(R(street((net >= 0 ? '+' : '−') + balAmount(Math.abs(net)))), 'bm', { style: { color: net >= 0 ? COLORS.good : COLORS.main } }),
      t(street(`(left: ${balAmount(left)})`), 'bs c-soft'),
      t(R(m.txid.slice(0, 8) + '…' + m.txid.slice(-6)), 'bs c-faint mono')),
    t(pending ? 'in mempool · 0 conf' : `${m.confirmations} conf` + (m.confirmations >= 6 ? '  ✓' : ''), 'bs', { style: { color: pending ? COLORS.warn : m.confirmations >= 6 ? COLORS.good : COLORS.soft } }))
      .also(() => txDetail({ txid: m.txid, confirmations: m.confirmations }, a, null, { noBump: true }));
    left -= net;
    return r;
  });
  return [rows, wtMore(moves.length - shown, a, 'ACTIVITY')];
}

/** COINS: by address, each group largest coin first, groups by their newest coin (JamTabsLogic.coinGroups). */
function jamCoinsTab(j, coins, a) {
  if (!coins.length) return explain('No coins in this jar.');
  const depth = c => c.pending ? 0 : c.confirmations;
  const by = new Map(); for (const c of coins) { if (!by.has(c.address)) by.set(c.address, []); by.get(c.address).push(c); }
  const groups = [...by.entries()].map(([ad, l]) => [ad, l.slice().sort((x, y) => y.value - x.value)])
    .sort((x, y) => Math.min(...x[1].map(depth)) - Math.min(...y[1].map(depth)) || y[1].reduce((s, c) => s + c.value, 0) - x[1].reduce((s, c) => s + c.value, 0));
  const folded = wtFolded(), shown = wtShown('COINS');
  const coinRow = (c, inner) => {
    const r = row('rowtap item', weight(inner ? t(R(`${c.txid.slice(0, 8)}…:${c.vout}`), 'bs c-soft')
        : [t(R(shortAddress(c.address)), 'bm c-main'), t(R(`${c.path}  ·  ${jamWhere(c)}`), 'bs c-faint')],
      c.coinbase ? t('⛏ mined reward', 'bs c-warn') : null),
      col('ae', t(R(street(balAmount(c.value))), 'bm b', { style: { color: a } }),
        t(jamConf(c), 'bs', { style: { color: c.pending ? COLORS.warn : c.confirmations >= 6 ? COLORS.good : COLORS.soft } }))).also(() => jamCoinDialog(c, a));
    if (inner) r.style.marginLeft = '16px';
    return r;
  };
  const out = [t(R(tr('{0} coins · tap one for its details').replace('{0}', coins.length)), 'bs c-faint'), spacer(4)];
  groups.slice(0, shown).forEach(([ad, l]) => {
    if (l.length === 1) return out.push(coinRow(l[0], false));
    const isOpen = folded.has(ad);
    out.push(row('rowtap item', weight(t(R(shortAddress(ad)), 'bm c-main'), t(R(`${l[0].path}  ·  ${jamWhere(l[0])}`), 'bs c-faint'),
      t(R((isOpen ? '▾ ' : '▸ ') + tr(`${l.length} coins`)), 'bs', { style: { color: a, padding: '2px 0' } })),
      t(R(street(balAmount(l.reduce((s, c) => s + c.value, 0)))), 'bm b', { style: { color: a } })).also(() => wtToggle(ad)));
    if (isOpen) l.forEach(c => out.push(coinRow(c, true)));
  });
  out.push(wtMore(groups.length - shown, a, 'COINS'));
  return out;
}

/** MINED: rewards still maturing, as the hot wallet's MINED (tabs.js), for the jar picked or all. */
function jamMinedTab(m, a) {
  if (!m || !m.coins.length) return explain('No mined rewards maturing. A reward of a block mined to this wallet shows here, with its confirmations, until it can be spent.');
  return wtMined({ maturing: m }, a);
}

/**
 * ADDRESSES: every address looked at, in derivation order: jar by jar (one, or all five), receive then change, and
 * the fidelity bonds' last when every jar is shown, each under its heading ("Apricot · receive").
 */
function jamAddressesTab(j, a) {
  const all = j.addresses || [];
  const list = all.filter(r => r.chainIndex === 2 ? jamAll() : jamAll() || r.jar === JM.jar)
    .sort((x, y) => (x.chainIndex === 2) - (y.chainIndex === 2) || (x.jar || 0) - (y.jar || 0) || x.chainIndex - y.chainIndex || x.index - y.index);
  if (!list.length) return explain('No addresses looked at yet: pull down to refresh.');
  const head = r => r.chainIndex === 2 ? tr('fidelity bonds') : (jamAll() ? JARS[r.jar || 0] + ' · ' : '') + tr(r.chainIndex === 0 ? 'receive' : 'change');
  const used = list.filter(r => r.used).length, funded = list.filter(r => r.total > 0).length, fresh = list.filter(r => !r.used).length;
  const coins = j.coins || [];
  const out = [t(R(tr('{0} used · {1} with balance · {2} unused').replace('{0}', used).replace('{1}', funded).replace('{2}', fresh)), 'bs c-soft'),
    explain('In derivation order. Tap an address to copy it or open it on the explorer.'), spacer(4)];
  const shown = wtShown('ADDRESSES');
  let last = null;
  list.slice(0, shown).forEach(r => {
    const hd = head(r);
    if (hd !== last) { out.push(spacer(4), label(R(hd), COLORS.soft)); last = hd; }
    const state = r.total > 0 ? 'used · has balance' : r.used ? 'used · empty now' : 'unused';
    const color = r.total > 0 ? a : r.used ? COLORS.faint : COLORS.good;
    const cs = coins.filter(c => c.path === r.path);
    out.push(row('rowtap item', weight(t(R(shortAddress(r.address)), 'bm', { style: { color: r.used && !r.total ? COLORS.soft : COLORS.main } }),
      t(R(`#${r.index} · ` + tr(state)), 'bs', { style: { color } })),
      t(R(r.total > 0 ? street(balAmount(r.total)) : '—'), r.total > 0 ? 'bm b' : 'bm c-faint', { style: r.total > 0 ? { color: a } : null }))
      .also(() => txDetail(null, a, `${r.path} · ` + (r.total > 0 ? 'used · ' + street(balAmount(r.total)) : r.used ? 'used · empty now' : 'unused'), { kind: 'address', id: r.address,
        extra: cs.map(c => t(R(street(balAmount(c.value)) + ' · ' + tr(jamConf(c)) + ` · ${c.txid.slice(0, 8)}…:${c.vout}`), 'bs c-soft')) })));
  });
  out.push(wtMore(list.length - shown, a, 'ADDRESSES'));
  return out;
}

// ------------------------------------------------------------------ 5 JARS · EARNINGS · BONDS

const JAM_BOTTOM = [['JARS', '5 JARS'], ['EARNINGS', 'EARNINGS'], ['BONDS', 'BONDS']];

function jamBottom(j, a) {
  const tab = JAM_BOTTOM.some(x => x[0] === JM.bottom) ? JM.bottom : 'JARS';
  const bar = h('div', { class: 'wtabs' }, JAM_BOTTOM.map(([k, l]) => h('div', { class: 'wtab' + (k === tab ? ' on' : ''), style: { '--a': a, flexBasis: '33%' },
    onclick: () => { JM.bottom = k; render(); } }, h('div', { class: 'wtname' }, l), h('div', { class: 'wtline' }))));
  const body = tab === 'EARNINGS' ? jamEarns(j, a) : tab === 'BONDS' ? jamBonds(j, a) : jamJarsList(j, a);
  return panel(a, bar, spacer(10), body);
}

/** The five jars with their balances and what each earned as a maker; the picked one in the accent. */
function jamJarsList(j, a) {
  const per = (j.earnings || {}).perJar || [];
  const rows = (j.jars || []).map(x => {
    const on = x.jar === JM.jar, e = per[x.jar] || { count: 0, total: 0 };
    const r = row('rowtap jarrow' + (on ? ' on' : ''), weight(
      t(jamJarName(x.jar), 'bl', { style: { color: on ? a : COLORS.main } }),
      t(R(`${tr(`jar #${x.jar}`)} · m/84'/${j.coinType || 0}'/${x.jar}'`), 'bs c-faint'),
      e.count > 0 ? t(R(street('+' + groupSats(e.total) + ' sats') + ' · ' + tr(e.count === 1 ? '1 CoinJoin as a maker' : `${e.count} CoinJoins as a maker`)), 'bs c-good') : null),
    col('ae', t(R(street(balAmount(x.total))), 'bm b', { style: { color: x.total > 0 ? COLORS.main : COLORS.faint } }),
      t(x.coins.length === 1 ? '1 coin' : `${x.coins.length} coins`, 'bs c-faint'))).also(() => { JM.jar = on ? null : x.jar; S.wtShown = {}; render(); });
    r.style.setProperty('--a', a);
    return r;
  });
  return [rows, spacer(4), t('Tap a jar to see its activity, coins and addresses above.', 'bs c-faint')];
}

/**
 * EARNINGS: what the wallet (or the picked jar) earned as a maker, worked out from its own transactions (Jam is not
 * asked: this wallet only watches). "-" when it never was a maker.
 */
function jamEarns(j, a) {
  const all = j.earnings || { count: 0, total: 0, joins: [], perJar: [] };
  const e = jamAll() ? all : Object.assign({}, (all.perJar || [])[JM.jar] || { count: 0, total: 0 }, { joins: (all.joins || []).filter(m => m.jar === JM.jar) });
  const lab = label(jamAll() ? 'Earns' : R(tr('Earns') + ' · ' + JARS[JM.jar]), a);
  if (!e.count) return [lab, spacer(6), t(R('-'), 'hm c-faint')];
  const rows = e.joins.map(m => {
    const r = row('rowtap', weight(t(R(street('+' + groupSats(m.earned) + ' sats')), 'bm c-good'),
      m.jar != null ? t(R(JARS[m.jar] + ' · ' + tr(`jar #${m.jar}`)), 'bs c-soft') : null,
      t(R(m.txid.slice(0, 8) + '…' + m.txid.slice(-6)), 'bs c-faint')),
    t(m.pending ? 'in mempool · 0 conf' : `${m.confirmations} conf`, 'bs', { style: { color: m.pending ? COLORS.warn : COLORS.soft } }))
      .also(() => txDetail({ txid: m.txid, confirmations: m.confirmations }, a, null, { noBump: true }));
    r.style.padding = '3px 0';
    return r;
  });
  return [lab, spacer(6),
    t(R(street('+' + groupSats(e.total) + ' sats')), 'hm c-good'),
    t(e.count === 1 ? '1 CoinJoin as a maker' : `${e.count} CoinJoins as a maker`, 'bs c-soft'),
    explain('In each CoinJoin where you were a maker: what came back to you over what you put in (the maker\'s fee less your part of the mining fee). Each one counts in the jar its coins came from.'),
    spacer(4), rows];
}

/** BONDS: every bond of the export: amount, locktime (unlock date) and what to do about it. */
function jamBonds(j, a) {
  const bonds = j.bonds || [];
  if (!bonds.length) return [label('Fidelity bonds', a), spacer(6),
    explain('No fidelity bonds in this export. Bonds are created in Jam (Earn); import the export again afterwards.')];
  const day = s => new Date(s * 1000).toISOString().slice(0, 10);
  const items = bonds.map((b, i) => {
    const st = b.status;
    const [text, color] = st == null ? ['Not checked yet', COLORS.faint]
      : st === 'UNFUNDED' ? ['Not funded yet: no coins at this bond\'s address.', COLORS.faint]
        : st === 'PENDING' ? [`Waiting for its first confirmation; locked until ${b.date}`, COLORS.warn]
          : st === 'LOCKED' ? [`🔒 Locked until ${b.date} (in ${b.days} days)`, COLORS.main]
            : st === 'UNLOCKED' ? ['🔓 Unlocked: spend or renew it from Jam.', COLORS.warn]
              : st === 'VALUE_ZERO' ? ['Its value is now zero: renew it from Jam to keep being picked as a maker.', COLORS.bad]
                : ['Spent: these coins left the bond.', COLORS.faint];
    const live = st === 'LOCKED' || st === 'UNLOCKED';
    const coin = (j.bondCoins || []).find(c => `${c.txid}:${c.vout}` === b.coin) || (j.bondCoins || []).find(c => c.address === b.address);
    return [i ? spacer(10) : null,
      row('', t(R(b.value != null ? street(groupSats(b.value) + ' sats') : '—'), 'bl c-main grow'), t(R(b.date), 'bs c-soft')),
      t(text, 'bs', { style: { color } }),
      live && b.zeroAt ? t(`Counts for makers until ${day(b.zeroAt)}`, 'bs c-faint') : null,
      live && b.currentValue != null ? t(`Bond value now: ${groupSats(b.currentValue)}`, 'bs c-faint') : null,
      b.extraValue > 0 ? t(street(`Plus ${groupSats(b.extraValue)} sats sent again to the same address: locked too, but they add nothing to the bond.`), 'bs c-warn') : null,
      t(R(`${shortAddress(b.address)}  ·  ${b.path}`), 'bs' + (coin ? ' tap' : ''), { style: { color: coin ? a : COLORS.faint }, onclick: coin ? () => jamCoinDialog(coin, a) : null })];
  });
  return [label('Fidelity bonds', a), spacer(6), items,
    spacer(8), explain(`Alerts: ${j.unlockWarningDays || 7} days before a bond unlocks, when it unlocks and when it no longer counts. They arrive as StartOS notifications, through your Telegram bot if you set one (COINJOIN tab), and here.`)];
}

/** ⚙ of the JM wallet: import again (a new bond), the node, forget it. */
function jamSettings(a) {
  const j = JM.st || {};
  return panel(a, label('JoinMarket wallet', a), spacer(6),
    explain('Watched from Jam\'s export: the account keys of the five jars and your fidelity bonds, no private key. Created a new bond? In Jam open Settings › View in Kilowallet (read-only) again and import it here: it replaces this import with the full current set.'),
    tbtn('IMPORT AGAIN FROM JAM', a, () => jamImportDialog(true), 'bs', { style: { alignSelf: 'flex-start' } }),
    spacer(10), label('Node', a), spacer(6),
    explain('Read from your own node by RPC, like the BTC wallet: the node watches the jars\' public keys and the bonds\' addresses, no private key.'),
    j.node ? t(R(tr('node wallet: ') + j.node), 'bs c-faint') : null,
    explain('A pruned node works: it looks back only as far as it keeps blocks, so movements older than that are not listed (the coins and the bonds are).'),
    spacer(10),
    explain('Notifications: a warning 7 days before a bond unlocks, when it unlocks and when it no longer counts: StartOS notifications, and your Telegram bot if you set one (COINJOIN tab).'),
    spacer(6), tbtn('FORGET THE JOINMARKET WALLET', COLORS.bad, () => forgetDialog(a, false, 'jam'), 'bs', { style: { alignSelf: 'flex-start' } }));
}

/** Import (or import again) Jam's export: paste the text, or scan its QR (JamImportDialog). */
function jamImportDialog(again) {
  const a = COLORS.jam;
  const st = { text: '', since: '' };
  const err = t('', 'bs c-bad');
  const box = field({ label: R('kilowallet-jm:v1:…'), area: true, rows: 4, cls: 'ondlg', oninput: v => { st.text = v; err.textContent = ''; upd(); } });
  const since = field({ label: 'made around (optional), e.g. 2026-05-01', cls: 'ondlg', oninput: v => { st.since = v.trim(); } });
  const scan = hasCamera() ? tbtn('📷  Scan a QR', a, () => scanQr(v => { st.text = v.trim(); box.input.value = st.text; upd(); }), 'bs') : null;
  const go = tbtn('WATCH IT', COLORS.faint, async () => {
    if (!st.text.trim()) return;
    const sinceTs = /^\d{4}-\d{2}-\d{2}$/.test(st.since) ? Math.floor(new Date(st.since + 'T00:00:00Z').getTime() / 1000) : 0;
    try {
      if (again) { JM.st = await api('jam/import', { export: st.text.trim(), since: sinceTs }); d.close(); S.showSettings = false; render(); return; }
      let pw = null;
      if (S.me && S.me.mode) { try { pw = await askPassword('Your wallet password', 'The same password opens all your wallets on this server'); } catch { return; } }
      else { try { pw = await newWalletPassword('Protect your wallet', 'Choose the password that opens it on this server'); } catch { return; } }
      await api('setup/jam', { export: st.text.trim(), since: sinceTs, password: pw });
      d.close(); JM.st = null; await setupDone(Promise.resolve(true));
    } catch (e) { err.textContent = tr(e.message); }
  });
  const upd = () => { go.style.color = st.text.trim() ? a : COLORS.faint; };
  const d = dialog({ title: 'Watch a JoinMarket wallet', body: [
    t('A THIRD wallet, apart from the hot and the watch-only ones: your Jam (JoinMarket) wallet, read-only. You see its five jars, their movements and your fidelity bonds, and you are told when a bond unlocks. It cannot send: spending, bonds included, stays in Jam.', 'bs'),
    t('In Jam: Settings › View in Kilowallet (read-only). Scan the QR code or paste the text. Importing again replaces the previous JoinMarket wallet.', 'bs c-faint'),
    box, scan, since,
    t('Your node looks back from that day for the wallet\'s movements; left empty, from its oldest coin. A pruned node can only look back as far as it keeps blocks.', 'bs c-faint'),
    err],
  buttons: [tbtn('CANCEL', COLORS.soft, () => d.close()), go] });
  upd();
}

/** On the first screen: the JoinMarket wallet as the first (or only) wallet of this server. */
function jamOnboardingPanel() {
  return panel(COLORS.jam, label('JoinMarket wallet (Jam)', COLORS.jam), spacer(8),
    explain('Paste Jam\'s export (Settings › View in Kilowallet) to watch your JoinMarket wallet, read-only: its five jars, what it earned as a maker and your fidelity bonds, with an alert when one unlocks.'),
    spacer(10), btn('IMPORT FROM JAM', { full: true, cls: 'tm', color: COLORS.jam, onclick: () => jamImportDialog(false) }));
}
