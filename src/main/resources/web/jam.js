// 🫙 JM: the Jam (JoinMarket) wallet, read-only, as the app's third wallet (JamScreen): its five jars
// and their coins, the movements of the jars you open, what it earned as a maker, and its fidelity
// bonds with their state and alerts. Read from your own node by the server (JamWallet.kt); no key.
'use strict';

const JM = { st: null, open: new Set(), settings: false };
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
  parts.push(jamAlertsPanel(j, a), jamTotal(j, a), jamJars(j, a));
  if (JM.open.size) parts.push(jamMoves(j, a));
  parts.push(jamEarns(j, a), jamBonds(j, a), spacer(30));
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

/** The five jars; each opens its coins (and its movements below). */
function jamJars(j, a) {
  const rows = (j.jars || []).map(x => {
    const open = JM.open.has(x.jar);
    const head = row('rowtap', t(R(open ? '▾' : '▸'), 'bs c-faint', { style: { width: '18px' } }),
      weight(t(R(x.name), 'bl c-main'), t(R(`jar #${x.jar} · m/84'/${j.coinType || 0}'/${x.jar}'`), 'bs c-faint')),
      t(R(street(groupSats(x.total) + ' sats')), 'bm', { style: { color: x.total > 0 ? COLORS.main : COLORS.faint } }))
      .also(() => { open ? JM.open.delete(x.jar) : JM.open.add(x.jar); render(); });
    head.style.padding = '6px 0';
    if (!open) return head;
    const coins = x.coins.length ? x.coins.map(c => jamCoinRow(c, a)) : [t('No coins in this jar.', 'bs c-faint')];
    return [head, h('div', { class: 'col', style: { paddingLeft: '20px', paddingBottom: '6px' } }, coins)];
  });
  return panel(a, label('Jars', a), spacer(6), rows);
}

function jamCoinRow(c, a) {
  const r = row('rowtap', weight(t(R(street(groupSats(c.value) + ' sats')), 'bm c-main'), t(R(`${shortAddress(c.address)}  ·  ${c.path}`), 'bs c-faint')),
    t(c.pending ? 'in mempool · 0 conf' : `${c.confirmations} conf`, 'bs', { style: { color: c.pending ? COLORS.warn : COLORS.soft } }))
    .also(() => jamCoinDialog(c, a));
  r.style.padding = '3px 0';
  return r;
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

/** The movements of the open jars, in a card of their own (what each did to those jars). */
function jamMoves(j, a) {
  const open = [...JM.open].sort();
  const names = open.map(i => JARS[i]).join(', ');
  const moves = (j.transactions || []).map(m => ({ m, net: open.reduce((s, i) => s + (m.jars[String(i)] || 0), 0) }))
    .filter(x => Object.keys(x.m.jars).some(k => open.includes(Number(k))));
  let left = open.reduce((s, i) => s + ((j.jars[i] || {}).total || 0), 0);
  const rows = moves.slice(0, 30).map(({ m, net }) => {
    const pending = !m.confirmations;
    const r = row('rowtap', weight(
      t(R(street((net >= 0 ? '+' : '−') + groupSats(Math.abs(net)) + ' sats')), 'bm', { style: { color: net >= 0 ? COLORS.good : COLORS.main } }),
      t(street(`(left: ${groupSats(left)} sats)`), 'bs c-soft'),
      t(R(m.txid.slice(0, 8) + '…' + m.txid.slice(-6)), 'bs c-faint')),
    t(pending ? 'in mempool · 0 conf' : `${m.confirmations} conf` + (m.confirmations >= 6 ? '  ✓' : ''), 'bs', { style: { color: pending ? COLORS.warn : m.confirmations >= 6 ? COLORS.good : COLORS.soft } }))
      .also(() => txDetail({ txid: m.txid, confirmations: m.confirmations }, a, null, { noBump: true }));
    r.style.padding = '3px 0';
    left -= net;
    return r;
  });
  return panel(a, label(R(tr('Movements') + ' · ' + names), a), spacer(6),
    rows.length ? rows : t('No movements yet.', 'bs c-faint'), moves.length > 30 ? t(`… and ${moves.length - 30} more`, 'bs c-faint') : null);
}

/**
 * Earns: what the wallet earned as a maker, worked out from its own transactions (Jam is not asked:
 * this wallet only watches). "-" when it never was a maker.
 */
function jamEarns(j, a) {
  const e = j.earnings || { count: 0, joins: [] };
  if (!e.count) return panel(a, label('Earns', a), spacer(6), t(R('-'), 'hm c-faint'));
  const rows = e.joins.map(m => {
    const r = row('rowtap', weight(t(R(street('+' + groupSats(m.earned) + ' sats')), 'bm c-good'),
      m.jar != null ? t(R(JARS[m.jar] + ' · ' + tr(`jar #${m.jar}`)), 'bs c-soft') : null,
      t(R(m.txid.slice(0, 8) + '…' + m.txid.slice(-6)), 'bs c-faint')),
    t(m.pending ? 'in mempool · 0 conf' : `${m.confirmations} conf`, 'bs', { style: { color: m.pending ? COLORS.warn : COLORS.soft } }))
      .also(() => txDetail({ txid: m.txid, confirmations: m.confirmations }, a, null, { noBump: true }));
    r.style.padding = '3px 0';
    return r;
  });
  return panel(a, label('Earns', a), spacer(6),
    t(R(street('+' + groupSats(e.total) + ' sats')), 'hm c-good'),
    t(e.count === 1 ? '1 CoinJoin as a maker' : `${e.count} CoinJoins as a maker`, 'bs c-soft'),
    explain('In each CoinJoin where you were a maker: what came back to you over what you put in (the maker\'s fee less your part of the mining fee). Each one counts in the jar its coins came from.'),
    spacer(4), rows);
}

/** Every bond of the export: amount, unlock date and what to do about it. */
function jamBonds(j, a) {
  const bonds = j.bonds || [];
  if (!bonds.length) return panel(a, label('Fidelity bonds', a), spacer(6),
    explain('No fidelity bonds in this export. Bonds are created in Jam (Earn); import the export again afterwards.'));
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
  return panel(a, label('Fidelity bonds', a), spacer(6), items,
    spacer(8), explain(`Alerts: ${j.unlockWarningDays || 7} days before a bond unlocks, when it unlocks and when it no longer counts. They arrive as StartOS notifications, through your Telegram bot if you set one (COINJOIN tab), and here.`));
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
