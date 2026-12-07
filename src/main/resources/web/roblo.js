// 🤖 ROBLO: the Roblosats client inside Kilowallet, as the app's ROBLO tab. The client runs in a
// SANDBOXED iframe (/roblo/, an origin of its own: no cookie, no wallet API, no access to this
// page); its bridge (window.AndroidAppRobosats) runs on the server. This page only passes the
// client's calls to /api/roblo/call and the server's answers (long poll /api/roblo/poll) back into
// the iframe, and shows the wallet's own sheets when the client asks to pay or for an address.
'use strict';

const ROBLO_ACCENT = '#8E7CF0';
const RB = { on: false, page: null, frame: null, box: null, polling: false, state: null, sheet: null, gen: 0 };

/** The box the iframe lives in: outside #app, so the page's re-renders never reload the client. */
function robloBox() {
  if (!RB.box) {
    RB.box = h('div', { id: 'roblo', class: 'hidden' });
    document.body.append(RB.box);
  }
  return RB.box;
}

/** Into the ROBLO tab: the client loads once per unlock and keeps running while you look elsewhere. */
async function enterRoblo() {
  RB.on = true; S.showSettings = false; render();
  try { RB.state = await api('roblo/state'); } catch (e) { toast(e.message); }
  render();
  if (!RB.state || !RB.state.tor) return; // the tab explains it
  if (!RB.frame) await openRoblo();
  placeRoblo();
}

function leaveRoblo() { RB.on = false; placeRoblo(); render(); }

async function openRoblo() {
  const gen = ++RB.gen;
  let r;
  try { r = await api('roblo/open', {}); } catch (e) { toast(e.message); return; }
  if (gen !== RB.gen) return;
  RB.page = r.page; RB.info = r.info; RB.explorer = r.explorer;
  const f = h('iframe', { src: 'roblo/index.html', title: 'Roblosats', referrerpolicy: 'no-referrer', allow: 'clipboard-write' });
  // The page's own policy sandboxes it too; this keeps it sandboxed in any browser.
  f.setAttribute('sandbox', 'allow-scripts allow-forms allow-popups allow-popups-to-escape-sandbox allow-downloads');
  RB.frame = f;
  robloBox().replaceChildren(f);
  pollRoblo(gen);
}

/** The page went away on the server (locked, idle, opened in another tab): the iframe goes too. */
function closeRoblo(why) {
  RB.gen++; RB.page = null; RB.polling = false;
  if (RB.frame) { RB.frame.remove(); RB.frame = null; }
  if (RB.sheet) { RB.sheet.close(); RB.sheet = null; }
  if (why) RB.closedWhy = why;
  placeRoblo();
}

/** The iframe shows under the top bar while the ROBLO tab is on (and the wallet unlocked). */
function placeRoblo() {
  const box = robloBox();
  const show = RB.on && RB.frame && S.me && S.me.unlocked && !S.showSettings;
  box.classList.toggle('hidden', !show);
  if (!show) return;
  const bar = document.getElementById('roblo-top');
  box.style.top = (bar ? Math.max(0, bar.getBoundingClientRect().bottom) : 64) + 'px';
}
window.addEventListener('resize', () => placeRoblo());

// ------------------------------------------------------------------ calls and answers

window.addEventListener('message', e => {
  if (!RB.frame || e.source !== RB.frame.contentWindow) return;
  const d = e.data;
  if (!d || typeof d !== 'object') return;
  if (d.kw === 'roblo-ready') { RB.frame.contentWindow.postMessage({ kw: 'roblo-info', info: RB.info, explorer: RB.explorer }, '*'); return; }
  if (d.kw !== 'roblo' || typeof d.m !== 'string' || !Array.isArray(d.a) || !RB.page) return;
  fetch('/api/roblo/call', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ page: RB.page, m: d.m, a: d.a }) })
    .then(r => { if (r.status === 410) closeRoblo('closed'); else if (r.status === 401) robloLocked(); })
    .catch(() => {});
});

async function pollRoblo(gen) {
  RB.polling = true;
  let fails = 0;
  while (gen === RB.gen && RB.page) {
    let r;
    try { r = await fetch('/api/roblo/poll?page=' + encodeURIComponent(RB.page)); } catch { r = null; }
    if (gen !== RB.gen) return;
    if (!r) { if (++fails > 20) { closeRoblo('the server does not answer'); render(); return; } await new Promise(z => setTimeout(z, 2000)); continue; }
    if (r.status === 401) { robloLocked(); return; }
    if (r.status === 410) { closeRoblo('closed'); render(); return; }
    const j = await r.json().catch(() => null);
    if (!j || !Array.isArray(j.events)) { await new Promise(z => setTimeout(z, 2000)); continue; }
    fails = 0;
    for (const ev of j.events) robloEvent(ev);
  }
}

function robloEvent(ev) {
  if (!ev || !RB.frame) return;
  switch (ev.t) {
    case 'js': RB.frame.contentWindow.postMessage({ kw: 'roblo-ev', fn: ev.fn, args: ev.args }, '*'); break;
    case 'copy': copyText(ev.text).then(() => toast(tr('Copied'))).catch(() => {}); break;
    case 'reload': { const gen = RB.gen; closeRoblo(); if (gen) openRoblo().then(placeRoblo); break; }
    case 'wallet': robloWalletSheet(); break;
    case 'closed': closeRoblo(ev.why); render(); break;
  }
}

function robloLocked() { closeRoblo(); RB.on = false; if (S.me) S.me.unlocked = false; render(); }

// ------------------------------------------------------------------ the tab itself

/** The top of the ROBLO tab: what runs where, and why it may not run. */
function robloView() {
  const st = RB.state;
  const a = ROBLO_ACCENT;
  if (!st) return panel(a, row('gap10', dot(a, true), t('Opening Roblosats…', 'bm', { style: { color: a } })));
  if (!st.tor) return panel(a, label('Roblosats needs Tor', a), spacer(8),
    explain('Roblosats goes to its coordinators through Tor, and this server has no Tor proxy. On StartOS and Umbrel the package gives it one: restart Kilowallet after installing or starting Tor.'));
  if (!RB.frame) return panel(a, t(RB.closedWhy ? 'Roblosats was closed: ' + RB.closedWhy : 'Roblosats is not open.', 'bs c-soft'), spacer(8),
    btn('OPEN ROBLOSATS', { full: true, cls: 'tm', color: a, onclick: async () => { RB.closedWhy = null; await openRoblo(); render(); placeRoblo(); } }));
  return null;
}

// ------------------------------------------------------------------ the wallet's sheets (RobloSheets)

const orderText = ref => !ref ? 'new order' : (() => { const p = ref.split('/'); return `order #${p[1] || '?'} · ${(p[0] || '').replace(/^./, c => c.toUpperCase())}`; })();
const groups4 = s => s.replace(/(.{4})/g, '$1 ').trim();

async function robloWalletSheet() {
  let r;
  try { r = (await api('roblo/request')).request; } catch (e) { toast(e.message); return; }
  if (!r || RB.sheet) return;
  if (r.kind === 'pay') payRoblo(r); else if (r.kind === 'address') addressRoblo(r);
}

function robloCancel(r) { api('roblo/cancel', { uuid: r.uuid }).catch(() => {}); }

/** On-chain payment from this wallet: the coordinator's address and amount fixed; the fee is yours; signed with the password. */
function payRoblo(r) {
  const a = ROBLO_ACCENT;
  const st = { rate: String(Math.max(r.feeHint || 0, 1).toFixed(1)), review: null, busy: false };
  const body = h('div', { class: 'col gap8' });
  const err = t('', 'bs c-bad');
  let done = false;
  const close = (ok) => { if (!ok && !done) robloCancel(r); done = true; d.close(); RB.sheet = null; };
  const draw = () => {
    const parts = [t('To (the coordinator\'s address, fixed)', 'bs c-faint'), t(R(groups4(r.address)), 'bs mono'),
      t(R(`Amount: ${groupSats(r.sats)} sats (fixed)`), 'bm')];
    // Always paid from the hot wallet (as the app), whichever wallet is on screen.
    if (!hasWallet('hot')) parts.push(t('A watch-only wallet can\'t pay: pay it from another wallet with the QR code or address Roblosats shows.', 'bs c-soft'));
    else if (!st.review) {
      if (!isHot()) parts.push(t('It is paid from your hot wallet.', 'bs c-soft'));
      const f = field({ label: 'fee rate, sat/vB', value: st.rate, oninput: v => { st.rate = v; } });
      parts.push(f);
    } else {
      const v = st.review;
      parts.push(t(R(`Fee: ${groupSats(v.fee)} sats · coins: ${v.inputs}` + (v.change > 0 ? ` · change ${groupSats(v.change)} sats back to you` : '')), 'bs c-soft'));
      if (v.changeAddress) parts.push(t(R('Change: ' + v.changeAddress), 'bs c-faint mono'));
      if (v.concern) parts.push(t(v.concern, 'bs c-warn'));
      if (v.mixWarning) parts.push(t(v.mixWarning, 'bs c-warn'));
    }
    parts.push(err);
    body.replaceChildren(...parts);
    btns.replaceChildren(tbtn('CANCEL', COLORS.soft, () => close(false)),
      !hasWallet('hot') ? null : !st.review ? tbtn('REVIEW', a, review) : tbtn('CONFIRM & SIGN', a, confirm));
  };
  const btns = h('div', { class: 'row gap8' });
  const review = async () => {
    const rate = parseFloat(String(st.rate).replace(',', '.'));
    if (!(rate > 0)) { err.textContent = tr('Enter a fee rate.'); return; }
    err.textContent = '';
    try { st.review = await api('roblo/pay/prepare', { uuid: r.uuid, rate }); } catch (e) { err.textContent = tr(e.message); return; }
    draw();
  };
  const confirm = async () => {
    let pw;
    try { pw = await askPassword('Confirm it is you', 'Unlock to sign the payment'); } catch { return; }
    err.textContent = tr('Signing and sending…');
    try {
      const v = st.review;
      await api('roblo/pay/confirm', { draft: v.draft, password: pw, acceptFee: !!v.concern, acceptMix: !!v.mixWarning });
      done = true; close(true); toast(tr('Sent')); loadWallet().catch(() => {});
    } catch (e) { err.textContent = tr(e.message); }
  };
  const d = dialog({ title: R('Pay from Kilowallet · ' + orderText(r.order)), body: [body], buttons: [btns], dismiss: false });
  RB.sheet = d;
  draw();
}

/** An address of this wallet for Roblosats (payout, refund, bond return): shown with its derivation, then accepted. */
async function addressRoblo(r) {
  const a = ROBLO_ACCENT;
  let x;
  try { x = await api('roblo/address', { uuid: r.uuid }); } catch (e) { toast(e.message); robloCancel(r); return; }
  const what = { payout: 'to receive the bitcoin you buy', refund: 'for a refund', bond_return: 'for your bond to come back' }[r.purpose] || '';
  const d = dialog({ title: 'Use this address for Roblosats?', dismiss: false, body: [
    t(R(orderText(r.order) + (what ? ' · ' + what : '')), 'bs c-soft'),
    t(R(groups4(x.address)), 'bm mono'),
    t(R('Derivation: ' + x.path + ' · ' + tr(x.wallet === 'watch' ? 'your watch-only wallet' : 'your hot wallet')), 'bs c-faint')],
    buttons: [tbtn('CANCEL', COLORS.soft, () => { robloCancel(r); d.close(); RB.sheet = null; }),
      tbtn('USE IT', a, async () => {
        try { await api('roblo/address/confirm', { address: x.address }); d.close(); RB.sheet = null; } catch (e) { toast(e.message); }
      })] });
  RB.sheet = d;
}
