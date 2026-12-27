# Kilowallet server

Kilowallet, the Bitcoin BLAKE2b (BTC) wallet, for a home node: the same wallet code as the
[Android app](https://github.com/Kilombino/kilowallet) (a submodule), with a web app made for the
phone, that reads the chain straight from your own node — no Electrum server.

- **The app's screens.** The web page is the Android app's advanced mode, screen by screen: the
  wallet at the top, the BTC · COINJOIN · ARK tabs, the same cards, buttons, dialogs and settings,
  its colours and fonts (Droid Sans Mono and Roboto, the phone's), and its languages (the app's own
  translation tables: Spanish, English, Chinese, French, Italian, German, Catalan, Portuguese).
  A new wallet's words come from real dice rolls (50 for 12 words, 99 for 24, by SHA-256 as on a
  SeedSigner), are written down and optionally checked back before the wallet exists. Where the app
  asks for the fingerprint, the page asks for the wallet's password.

- **Three wallets, as the app** (since 0.13.0): 🔥 HOT (it signs), 👁 WATCH (an xpub; it sends by
  PSBT) and 🫙 JM, your Jam (JoinMarket) wallet read-only from Jam's `kilowallet-jm:v1:` export: its
  ALL JARS or one jar with ACTIVITY, COINS, MINED and ADDRESSES (since 0.16.0, as the app's 1.8.0), and
  below 5 JARS, EARNINGS (what it earned as a maker, the app's `JamLedger`) and BONDS: its fidelity bonds with their state, value and alerts (7 days before unlocking,
  unlocked, no longer counting: StartOS notifications, Telegram, the page). A switch at the top, one
  password and one vault for the three; each its own node wallet. A server with one wallet from
  before 0.13.0 keeps it as it is (a watch-only one moves to the WATCH slot, same node wallet).
  ROBLO pays from the hot wallet whichever is on screen; its addresses come from the one on screen.
- **One person, one node.** The node gets a *watch-only* descriptor wallet (the account key only,
  no private keys), which tracks history, the mempool and balances, pruned node included: no
  txindex needed. On a pruned node a restored or imported wallet also gets the coins it received
  before the node's prune height, from its UTXO set (`scantxoutset`, once): they count and can be
  spent; only their movements can't be listed.
- **Mined coins still maturing** (the node's `getbalances` `immature`) are not in the balance and
  never spendable; `/api/wallet` gives `immature` and `maturing` (each coin from `listsinceblock`,
  category `immature`, looked up once per tip and only when there are any: height, `unlockHeight` =
  height + the app's maturity — 100, 6 480 from block 973 440, 25 920 from 979 919 —, the tip at which
  the node's wallet frees it, and an estimated `unlockTime`
  from the last 144 blocks' pace, 10 min a block when that can't be read).
- **The keys never enter the node.** A hot wallet's words are encrypted on disk with your password
  (PBKDF2 600 000 rounds + AES-256-GCM) and asked for again before each send. Every input is signed
  with the unified sighash (0x21), so a spend can't be replayed on the SHA-256 chain.
- **Watch-only wallets send through a PSBT**, checked on the way back like in the app.
- Several recipients in one send, coin control, RBF, CPFP, a second confirmation for a fee that looks like a slip, contacts,
  street mode, USD/EUR prices (optional).
- **Coinjoin** (beta, opt-in): the app's COINJOIN tab, in the same pools as the app and
  [Kilojoin](https://github.com/Kilombino/kilojoin) (relay.kilombino.com, the app's own protocol
  code). Open a pool from whole coins with no change (or of an amount you type) or join one, pay up to five
  recipients from SEND through a new pool (a payment pool, Kilojoin v5, when the amounts differ), open a pool with
  asynchronous rounds (Kilojoin v6, as the app since 1.5.0: longer windows, every answer acknowledged by the creator,
  rounds written to disk before anything is acknowledged), ask to close, accept or refuse, sign after the server
  checks your output, change and fee; coins in a live round are left out of sends, and mixed coins
  are flagged so they are not spent together with others. RELEASE MY COIN (since 0.16.0, as the app's
  1.8.0): an hour after a signed v6 round got stuck, SEND moves its coins to a new address of this wallet
  of the pool's type (all of them, the fee you pick, RBF). A coin stuck in a pool (1.8.1) can also just be
  spent from COINS or coin control (SPEND IT); either way the round leaves the tab as soon as the spend is
  seen. Alerts through your own Telegram bot,
  a sound in the browser, StartOS notifications, and an optional sign-on-its-own. Native SegWit
  (bc1q) hot wallets only.
- **Ark** (beta, opt-in): the app's ARK tab, through the Paperclip Ark server
  (ark.paperclippool.xyz), with the same words as the wallet. Receive to an Ark address, a
  Lightning invoice or a reusable BOLT12 offer, or on-chain to a deposit that you MOVE INTO ARK;
  send to Ark, Lightning or a Bitcoin (BLAKE2b) address with the exact cost shown first; renew, coin control,
  emergency exit; alerts (StartOS notifications and Telegram) for payments, renewals and coins
  close to expiry. Hot wallets only.
- **PAY THROUGH JOINBLAKET** (as the app since 1.6.0): one payment to one address sent as the
  CoinJoin output (since 0.12.1 also a P2WSH, Taproot, P2SH or P2PKH address, with a warning: unlike a
  single-key bc1q it stands out among the CoinJoin's outputs) of a JoinMarket CoinJoin on the BTC chain, with makers that hold a fidelity bond
  (the app's own taker code). SEND shows the market (makers, minimum, maximum, the cost for the
  amount); you confirm each maker's fee and the mining fee before anything about your coins leaves
  the server. Needs Tor (the directories are onions). Hot wallets with bc1q addresses only.

Packaged for StartOS in [kilowallet-startos](https://github.com/Kilombino/kilowallet-startos).

## Run it

```
./gradlew fatJar
KILOWALLET_DATA=./data KILOWALLET_PORT=8080 \
BITCOIN_RPC_URL=http://127.0.0.1:8332/ BITCOIN_RPC_USER=… BITCOIN_RPC_PASS=… \
java -jar build/libs/kilowallet-server.jar
```

The node needs its wallet feature (not `disablewallet=1`).

On mainnet the server first checks that the node follows the BLAKE2b chain, at start and every
minute: from block 961,640 the BLAKE2b chain's headers are 164 bytes and the SHA-256 chain's are
still 80, so it reads the raw header of the node's best block (or, while it syncs, of its best
header). A node on the SHA-256 chain, a node stopped on the last block before the fork (a Knots
version without BLAKE2b) or one still syncing below it gets a page that says so and nothing else:
no watch-only wallet is created or loaded, nothing is scanned or sent. Tests on regtest or testnet
(`KILOWALLET_NETWORK` other than `blake2b`) skip it, and may set `KILOWALLET_RELAY` (for example
`ws://127.0.0.1:7777`) so their pools stay on a relay of their own.

### JoinBlaket and Tor

JoinBlaket's three directories are reached at once, as the app does since 1.6.4 (a round goes on
with those that answer, and a maker seen on more than one counts once), through a SOCKS5 proxy into
Tor: `KILOWALLET_TOR_SOCKS=host:port`
(on Umbrel the system's Tor proxy, `$TOR_PROXY_IP:$TOR_PROXY_PORT`; on StartOS the Tor service's
SOCKS port over the bridge). Unset, the page says Tor is not available and nothing else changes.
Chain lookups (makers' coins, fidelity bonds) and the broadcast go through the node by RPC. Used
PoDLE commitments are kept in `$KILOWALLET_DATA/joinblaket/commitments.json` (Python's format).
`curl http://127.0.0.1:$KILOWALLET_PORT/internal/joinblaket/probe` (loopback only) checks the whole
path read-only: the directories through Tor with nick authentication (the ones that answered are
listed), the orderbook, every bond valued on the node. Tests may point `KILOWALLET_JB_DIRECTORY` (and `KILOWALLET_JB_DIRECTORY_ID`) at a regtest
JoinMarket lab's directory, with a test `KILOWALLET_NETWORK` only.

### 🤖 ROBLO (Roblosats)

The app's ROBLO tab (Kilowallet 1.7.0): the Roblosats client, pinned in the Kilowallet submodule
(`kilowallet/roblo-client/CLIENT`, the app's own pin). `scripts/fetch-roblo-client.sh` puts it in
`roblo-bin/` (not in git; built from the pinned Roblosats commit, or copied from a zip you give it)
and the build refuses it unless its SHA-256 is the pin's.

- The client runs in your browser in a **sandboxed iframe** (`/roblo/`, CSP `sandbox` without
  `allow-same-origin`): it has an origin of its own, so it can't read or call the wallet's API with
  your session nor touch the wallet's page, and it has no network of its own. Its bridge
  (`window.AndroidAppRobosats`) is the app's code running on the server: the wallet page passes the
  client's calls to `/api/roblo/call` and the answers back (`/api/roblo/poll`, a long poll).
- Every request and WebSocket goes **through Tor** (`KILOWALLET_TOR_SOCKS`), with a circuit per
  robot. Roblosats' Clearnet mode is not offered on the server, and addresses of this machine or its
  network are refused. Without a Tor proxy the tab says so and opens nothing.
- What the client keeps (robot tokens, the Garage Key, its settings) is
  `$KILOWALLET_DATA/roblo/store.json` (mode 600), every value sealed with AES-256-GCM under a key
  kept inside the wallet's vault: it opens with the wallet's password and leaves memory when the
  wallet locks. Forgetting the wallet deletes it (keep your Garage Key / robot tokens).
- On-chain bonds and deposits are paid from this wallet in its own sheet (the coordinator's address
  and amount fixed, the fee yours, the password asked), and payout/refund/bond-return addresses come
  from it. There is no Lightning node here: Lightning bonds and escrows are paid from another wallet
  (the client shows the invoice and its QR) and the payout invoice is pasted.
- One ROBLO page at a time (opening it in another tab closes the first); no background notices.

Tests may set `KILOWALLET_ROBLO_LAB_ZIP` to a regtest lab's client (with a test `KILOWALLET_NETWORK`
only): the client then reaches nothing but the lab on this machine.

### Ark

The engine is the app's own: the Paperclip/bark wallet (Rust), as its own process
`kilombino-arkd`, from [Kilombino/paperclip-wallet-app](https://github.com/Kilombino/paperclip-wallet-app)
(branch `kilombino-esplora`, crate `kilombino-ark`). `scripts/build-ark.sh` builds it for amd64 and
arm64 into `ark-bin/` (not in git), where the Dockerfile takes it; outside a container point
`KILOWALLET_ARKD` at the binary. The server starts it on 127.0.0.1 with a random port and bearer
token, hands it the words over a pipe (never to disk) once the wallet is unlocked, and keeps it
running after a lock so it renews coins; after a restart it waits for the next unlock. Its data is
`$KILOWALLET_DATA/ark` (keep it in your backups: it is what the emergency exit needs).
Chain data comes from the node over RPC (needs `txindex=1` and a synced node), or from
mempool.kilombino.com's Esplora API if you choose so when activating.
