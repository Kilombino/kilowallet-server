package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.coinjoin.CoinjoinTx
import com.kilombino.pyblockwatch.coinjoin.PoolSession
import com.kilombino.pyblockwatch.coinjoin.Protocol
import com.kilombino.pyblockwatch.crypto.Bip32
import com.kilombino.pyblockwatch.crypto.Bip39
import com.kilombino.pyblockwatch.crypto.Hashes.toHex
import com.kilombino.pyblockwatch.crypto.Psbt
import com.kilombino.pyblockwatch.crypto.ScriptType
import com.kilombino.pyblockwatch.roblo.RobloWallet
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The web app and its JSON API. Everything past the static files needs a session cookie, got
 * by unlocking with the wallet password; a send is signed only after the password is given
 * again (the app's fingerprint). A hot wallet's words stay encrypted on disk ([Vault]) and in
 * memory only while unlocked.
 */
class Web(private val dir: File, private val rpc: Rpc, port: Int, arkRpc: ArkRpc = ArkRpc(null, null, null, null),
          /** PAY THROUGH JOINBLAKET (the app since 1.6.0): its Tor proxy, or none. */
          val joinblaket: JoinBlaket = JoinBlaket(dir, rpc, null),
          /** 🤖 ROBLO (the app since 1.7.0): the Roblosats client, on this server's Tor proxy. */
          roblo: Roblo? = null) {
    /** How the Ark engine reaches the node (the same RPC as the wallet's). */
    data class ArkRpc(val url: String?, val user: String?, val pass: String?, val cookie: String?)
    private val vault = Vault(dir)
    private val cfgFile = File(dir, "config.json")
    @Volatile private var secret: Vault.Secret? = null
    @Volatile private var token: String? = null
    /**
     * One of the BTC wallets, as the app's: 🔥 HOT (its words in the vault; it signs) or 👁 WATCH (an
     * account key only; it sends by PSBT). Since 0.13.0 the server holds both at once, with 🫙 JAM
     * (a Jam export, [JamWallet]) as the third, under the same vault and password, and the page
     * switches between them as the app does.
     */
    private class Slot(val id: String) {
        @Volatile var wallet: NodeWallet? = null
        /**
         * The hot wallet's Taproot (BIP-86) account, next to its own (BIP-84): a second watch-only
         * wallet in the node, set up at the first unlock after 0.3.0. Its coins count in the balance,
         * can be spent with the others and join Taproot pools. Never for WATCH.
         */
        @Volatile var walletTr: NodeWallet? = null
        @Volatile var error: String? = null
        @Volatile var importing = false
        val isHot: Boolean get() = id == HOT
        fun wallets(): List<NodeWallet> = listOfNotNull(wallet, walletTr)
        /** The account whose coins are of [t] (null if this wallet has none of that type). */
        fun walletFor(t: ScriptType): NodeWallet? = wallets().firstOrNull { it.type == t }
        fun walletOf(u: NodeWallet.Utxo): NodeWallet = walletFor(u.type) ?: wallet!!
    }
    private val hot = Slot(HOT)
    private val watch = Slot(WATCH)
    /** The 🫙 JAM wallet, once imported. */
    @Volatile private var jam: JamWallet? = null
    @Volatile private var jamError: String? = null
    @Volatile private var jamImporting = false
    // Coinjoin, PAY THROUGH JOINBLAKET and Ark are the hot wallet's: these name its accounts.
    private fun wallets(): List<NodeWallet> = hot.wallets()
    private fun walletFor(t: ScriptType): NodeWallet? = hot.walletFor(t)
    private fun walletOf(u: NodeWallet.Utxo): NodeWallet = hot.walletOf(u)
    private val drafts = ConcurrentHashMap<String, Spend.Draft>()
    /** Which wallet each open review belongs to (a watch-only review is never signed here). */
    private val draftSlot = ConcurrentHashMap<String, String>()
    private val server = HttpServer.create(InetSocketAddress(port), 0)
    private val rnd = SecureRandom()
    @Volatile private var market: JSONObject? = null
    /** Coinjoin rounds of this wallet (the app's COINJOIN tab). */
    val coinjoin = Coinjoin(dir, rpc) { wallets() }
    /** Other wallets a coinjoin's mixed outputs can go to (watch-only, Jam's Apricot). */
    val destinations = Destinations(dir, rpc).also { d ->
        coinjoin.destScripts = { id, type, n ->
            val dest = d.get(id)
            require(dest.type == type) { "${dest.label} has no addresses of this pool's type." }
            d.scripts(dest, n, coinjoin.heldScripts())
        }
        coinjoin.destWhich = { id -> d.list().firstOrNull { it.id == id }?.which() }
    }
    /** Open pools as last listed, so a join is checked against what the user saw. */
    @Volatile private var pools: List<Protocol.Terms> = emptyList()
    /** Mixed-coin warnings of the open reviews, by draft id. */
    private val mixWarnings = ConcurrentHashMap<String, String>()
    /** Ark (the app's ARK tab): the engine, run with this wallet's words. */
    val ark = ArkEngine(dir, arkRpc.url, arkRpc.user, arkRpc.pass, arkRpc.cookie, coinjoin) { runCatching { rpc.height() }.getOrNull() }
    /**
     * Which chain the node follows ([ChainCheck]), checked at start and every minute. Until it is
     * known to be the BLAKE2b chain nothing touches the node's wallets: no watch-only wallet is
     * created or loaded, nothing is scanned or sent, coinjoin rounds wait.
     */
    // Not known until the first check (a moment after start), test networks too: that first check
    // is what opens the wallet and starts the coinjoin rounds after a restart.
    @Volatile private var chain: ChainCheck.Result = ChainCheck.Result(ChainCheck.State.UNREACHABLE, detail = "not checked yet")
    @Volatile private var nodeWorkStarted = false

    /** 🤖 ROBLO: the Roblosats client's bridge and its store ([Roblo]). */
    val roblo: Roblo = roblo ?: Roblo(dir, joinblaket.torSocks, version = { version() })
    /** ROBLO's wallet requests: the review prepared for the request it pays (draft id → request uuid). */
    private val robloDrafts = ConcurrentHashMap<String, String>()
    /** ROBLO's address request: the address shown for it (request uuid → address). */
    private val robloAddresses = ConcurrentHashMap<String, Pair<Int, String>>()

    private fun version(): String = javaClass.`package`?.implementationVersion ?: VERSION

    init {
        migrate()
        coinjoin.secretProvider = { secret }
        coinjoin.load()
        // 16: ROBLO's page holds one in a long poll, and its calls come in bursts.
        server.executor = Executors.newFixedThreadPool(16)
        server.createContext("/") { ex -> runCatching { route(ex) }.onFailure { e -> runCatching { reply(ex, 400, err(e.message ?: "error")) } } }
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay({ runCatching { checkChain() } }, 0, 60, java.util.concurrent.TimeUnit.SECONDS)
        ark.startTimers()
        // 🫙 JAM's fidelity-bond alerts (as the app's background watcher): StartOS notifications and Telegram.
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay({ runCatching { jamAlerts() } }, 120, 900, java.util.concurrent.TimeUnit.SECONDS)
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay({ runCatching { this.roblo.sweep() } }, 30, 30, java.util.concurrent.TimeUnit.SECONDS)
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { ark.shutdown() } })
    }

    fun start() {
        server.start()
        // Prices for USD/EUR, from the same feed the app and the widget use (can be turned off).
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay({
            if (cfg().optBoolean("prices", true)) market = runCatching { fetchJson("https://mempool.kilombino.com/api/v1/blake2b/widget") }.getOrNull()
        }, 0, 15, java.util.concurrent.TimeUnit.MINUTES)
    }

    // ------------------------------------------------------------------ the node's chain

    @Synchronized private fun checkChain() {
        val was = chain
        val now = if (NodeWallet.testnet) ChainCheck.Result(ChainCheck.State.SKIPPED)
            else runCatching { ChainCheck.check(rpc) }.getOrElse { ChainCheck.Result(ChainCheck.State.UNREACHABLE, detail = it.message) }
        // A node that stops answering for a moment is not a different chain: keep a good verdict.
        if (now.state == ChainCheck.State.UNREACHABLE && was.ok) return
        chain = now
        if (now.state != was.state) System.err.println("Node chain: ${now.state} (${now.title()}) at block ${now.height}")
        if (now.ok && !was.ok) {
            // Opening is idempotent (a wallet already in the node is only loaded), so it runs again after a bad spell.
            runCatching { openWallet() }
            runCatching { openWatch() }
            runCatching { openJam() }
            if (!nodeWorkStarted) { nodeWorkStarted = true; coinjoin.startAll(); coinjoin.startPoolWatcher() }
        }
    }

    private fun requireChain() { check(chain.ok) { chain.title() + ". " + chain.message() } }

    // ------------------------------------------------------------------ config

    @Synchronized private fun cfg(): JSONObject = if (cfgFile.exists()) JSONObject(cfgFile.readText()) else JSONObject()
    @Synchronized private fun saveCfg(f: (JSONObject) -> Unit) {
        val o = cfg(); f(o)
        val tmp = File(dir, "config.json.tmp"); tmp.writeText(o.toString(2)); tmp.renameTo(cfgFile)
    }

    /** The hot wallet's place in config.json is the top level, as before 0.13.0 ("hot" or ""). */
    private fun mode(): String = cfg().optString("mode", "")
    private fun hasHot(): Boolean = mode() == "hot"
    private fun type(): ScriptType = runCatching { ScriptType.valueOf(cfg().optString("type", "P2WPKH")) }.getOrDefault(ScriptType.P2WPKH)
    /** 👁 WATCH: config.json's "watch" ({type, accountKey, keyOrigin}). */
    private fun watchCfg(): JSONObject? = cfg().optJSONObject("watch")?.takeIf { it.optString("accountKey").isNotEmpty() }
    private fun hasWatch(): Boolean = watchCfg() != null
    private fun watchType(): ScriptType = runCatching { ScriptType.valueOf(watchCfg()!!.optString("type", "P2WPKH")) }.getOrDefault(ScriptType.P2WPKH)
    /** 🫙 JAM: config.json's "jam" ({export, since}). */
    private fun jamCfg(): JSONObject? = cfg().optJSONObject("jam")?.takeIf { it.optString("export").isNotEmpty() }
    private fun hasJam(): Boolean = jamCfg() != null
    private fun hasAny(): Boolean = hasHot() || hasWatch() || hasJam()
    private fun slot(id: String): Slot = if (id == WATCH) watch else hot
    private fun has(id: String): Boolean = when (id) { HOT -> hasHot(); WATCH -> hasWatch(); JAM -> hasJam(); else -> false }

    /**
     * The wallet on screen: the page names it on every call (X-KW-View), so two tabs on different
     * wallets don't mix; else the one last chosen; else the first there is (hot, watch, JAM).
     */
    private fun viewOf(ex: HttpExchange?): String {
        val asked = ex?.requestHeaders?.getFirst("X-KW-View")
        if (asked != null && has(asked)) return asked
        val saved = cfg().optString("view")
        if (has(saved)) return saved
        return listOf(HOT, WATCH, JAM).firstOrNull { has(it) } ?: HOT
    }

    /**
     * Before 0.13.0 the server held ONE wallet, hot or watch-only, at config.json's top level. A
     * watch-only one moves to "watch" (its node wallet, addresses and history stay as they are: the
     * same files, the same node wallet); a hot one stays where it is. The old config is kept aside.
     */
    @Synchronized private fun migrate() {
        val c = cfg()
        if (c.optString("mode") != "watch") return
        runCatching { cfgFile.copyTo(File(dir, "config.json.pre-0.13"), overwrite = false) }
        saveCfg { o ->
            val w = JSONObject().put("type", o.optString("type", "P2WPKH")).put("accountKey", o.optString("accountKey"))
            if (o.has("keyOrigin")) w.put("keyOrigin", o.optString("keyOrigin"))
            o.put("watch", w).put("view", WATCH)
            o.remove("mode"); o.remove("type"); o.remove("accountKey"); o.remove("accountKeyTr"); o.remove("keyOrigin"); o.remove("createdHeight")
        }
        System.err.println("Moved the watch-only wallet to the WATCH slot (0.13.0: hot, watch-only and JAM side by side)")
    }

    /**
     * [restored]: an existing wallet (restored words or a watched key), whose past matters;
     * [rescanFrom] its creation time when the user knows it, else found from its oldest coin.
     */
    private fun openWallet(rescanFrom: Long? = null, restored: Boolean = false) {
        if (!hasHot()) { hot.wallet = null; hot.walletTr = null; return }
        val key = cfg().optString("accountKey").takeIf { it.isNotEmpty() } ?: return
        openSlot(hot, NodeWallet(dir, rpc, key, type()), rescanFrom, restored)
        openTaproot()
    }

    /** 👁 WATCH: its account key's node wallet (the same files and node wallet as a watch-only server before 0.13.0). */
    private fun openWatch(rescanFrom: Long? = null, restored: Boolean = false) {
        val c = watchCfg() ?: run { watch.wallet = null; return }
        openSlot(watch, NodeWallet(dir, rpc, c.getString("accountKey"), watchType()), rescanFrom, restored)
    }

    private fun openSlot(sl: Slot, w: NodeWallet, rescanFrom: Long?, restored: Boolean) {
        sl.error = null
        sl.importing = restored
        Thread {
            runCatching { requireChain(); w.ensure(rescanFrom ?: if (restored) w.autoSince() else null) }.also { sl.importing = false }.onFailure {
                sl.error = "The node could not open this wallet's history: ${it.message}. The node needs its wallet " +
                    "feature enabled (not disablewallet)."
            }
        }.start()
        sl.wallet = w
        warm(w)
    }

    /** 🫙 JAM: Jam's export in the node (made and looked back the first time, only loaded after). */
    private fun openJam(rescanFrom: Long? = null) {
        val c = jamCfg() ?: run { jam = null; return }
        val e = runCatching { com.kilombino.pyblockwatch.data.JoinMarket.parse(c.getString("export"), NodeWallet.testnet) }
            .getOrElse { jamError = it.message; return }
        val j = JamWallet(File(dir, "jam").apply { mkdirs() }, rpc, e)
        jamError = null
        val since = rescanFrom ?: if (c.has("since") && !c.isNull("since")) c.getLong("since") else null
        jamImporting = true
        Thread {
            runCatching { requireChain(); j.ensure(since) }.also { jamImporting = false }.onFailure {
                jamError = "The node could not open the JoinMarket wallet's history: ${it.message}. The node needs its wallet feature enabled (not disablewallet)."
            }
        }.start()
        jam = j
    }

    /** Derives the addresses a speed-up or a cancellation looks its coins up in, ahead of time (seconds of work). */
    private fun warm(w: NodeWallet) = Thread {
        runCatching { for (b in 0..1) for (i in 0 until OURS) w.script(b, i) }
    }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()

    /** The hot wallet's Taproot account, once its key is known (derived from the words at an unlock). */
    private fun openTaproot(rescanFrom: Long? = null) {
        if (!hasHot() || type() != ScriptType.P2WPKH) { hot.walletTr = null; return }
        val key = cfg().optString("accountKeyTr").takeIf { it.isNotEmpty() } ?: return
        val w = NodeWallet(dir, rpc, key, ScriptType.P2TR)
        Thread { runCatching { requireChain(); w.ensure(rescanFrom ?: runCatching { w.autoSince() }.getOrNull()) }
            .onFailure { System.err.println("Taproot account: ${it.message}") } }.start()
        hot.walletTr = w
        warm(w)
    }

    /** First unlock with the words after 0.3.0 (or a new wallet): work out and open the Taproot account. */
    private fun ensureTaproot(s: Vault.Secret) {
        if (!hasHot() || type() != ScriptType.P2WPKH || cfg().optString("accountKeyTr").isNotEmpty()) return
        saveCfg { it.put("accountKeyTr", Spend.accountKey(s, ScriptType.P2TR)) }
        openTaproot()
    }

    // ------------------------------------------------------------------ plumbing

    private fun err(m: String) = JSONObject().put("error", m)
    private fun ok() = JSONObject().put("ok", true)

    private fun reply(ex: HttpExchange, code: Int, body: Any, type: String = "application/json") {
        val bytes = (if (body is ByteArray) body else body.toString().toByteArray())
        ex.responseHeaders.add("Content-Type", type)
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.responseHeaders.add("X-Frame-Options", "DENY")
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun body(ex: HttpExchange): JSONObject =
        ex.requestBody.bufferedReader().use { it.readText() }.let { if (it.isBlank()) JSONObject() else JSONObject(it) }

    private fun authed(ex: HttpExchange): Boolean {
        val t = token ?: return false
        val c = ex.requestHeaders["Cookie"]?.joinToString(";") ?: return false
        return c.split(';').map { it.trim() }.any { it == "kw=$t" }
    }

    private val types = mapOf("html" to "text/html; charset=utf-8", "js" to "application/javascript; charset=utf-8",
        "css" to "text/css; charset=utf-8", "png" to "image/png", "json" to "application/manifest+json", "svg" to "image/svg+xml",
        "woff2" to "font/woff2", "wav" to "audio/wav")

    private fun static(ex: HttpExchange, name: String) {
        // The page, its fonts and the app's language tables (i18n/<lang>.json, from the Kilowallet submodule).
        if (!name.matches(Regex("(fonts/|i18n/)?[a-z0-9-]+(\\.[a-z0-9]+)+"))) return reply(ex, 404, err("not found"))
        val r = javaClass.getResourceAsStream("/web/$name")?.readBytes() ?: return reply(ex, 404, err("not found"))
        val type = if (name.startsWith("i18n/")) "application/json; charset=utf-8" else types[name.substringAfterLast('.')] ?: "application/octet-stream"
        reply(ex, 200, r, type)
    }

    private fun newSession(ex: HttpExchange) {
        val t = ByteArray(24).also { rnd.nextBytes(it) }.toHex(); token = t
        ex.responseHeaders.add("Set-Cookie", "kw=$t; Path=/; HttpOnly; SameSite=Strict")
    }

    /** The password again, for anything that spends or shows secrets (the app asks for the fingerprint). */
    private fun recheck(b: JSONObject): Vault.Secret {
        return try { vault.open(b.optString("password")) } catch (e: Vault.WrongPassword) { Thread.sleep(1500); throw e }
    }

    private fun fetchJson(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 15_000
        return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
    }

    // ------------------------------------------------------------------ routes

    private fun route(ex: HttpExchange) {
        val p = ex.requestURI.path
        // For the StartOS side only (same container): coinjoin events after a timestamp, to notify.
        if (p == "/internal/events") {
            if (!ex.remoteAddress.address.isLoopbackAddress) return reply(ex, 404, err("not found"))
            val since = ex.requestURI.query?.substringAfter("since=")?.substringBefore('&')?.toLongOrNull() ?: 0L
            return reply(ex, 200, JSONArray(coinjoin.events.filter { it.at > since }.map { eventJson(it) }))
        }
        // For the operator only (loopback): a read-only JoinBlaket check through Tor (directory, orderbook, bonds on the node).
        if (p == "/internal/joinblaket/probe") {
            if (!ex.remoteAddress.address.isLoopbackAddress) return reply(ex, 404, err("not found"))
            return reply(ex, 200, runCatching { joinblaket.probe() }.getOrElse { e -> err(e.message ?: e.toString()) })
        }
        // The BIP-39 word list, for the restore boxes' suggestions and the words check (as the app's).
        if (p == "/bip39.json") return reply(ex, 200, JSONArray(com.kilombino.pyblockwatch.crypto.Bip39Wordlist.WORDS), "application/json")
        if (p == "/roblo") { ex.responseHeaders.add("Location", "/roblo/"); ex.sendResponseHeaders(301, -1); ex.close(); return }
        if (p.startsWith("/roblo/")) return robloStatic(ex, p.removePrefix("/roblo/"))
        if (!p.startsWith("/api/")) return static(ex, if (p == "/") "index.html" else p.removePrefix("/"))
        if (p == "/api/state") return reply(ex, 200, JSONObject()
            // "mode": the first wallet there is (pages before 0.13.0 read only this); "wallets": which of the three exist.
            .put("mode", when { hasHot() -> HOT; hasWatch() -> WATCH; hasJam() -> JAM; else -> "" }).put("unlocked", authed(ex))
            .put("wallets", JSONObject().put(HOT, hasHot()).put(WATCH, hasWatch()).put(JAM, hasJam()))
            .put("view", if (hasAny()) viewOf(ex) else JSONObject.NULL)
            .put("version", version()).put("chain", chain.json()).put("node", rpc.statusJson()))
        // A node on another chain (or not known yet to be on this one): nothing but locking goes through.
        if (!chain.ok && p != "/api/lock") return reply(ex, 503, err(chain.title() + ". " + chain.message()).put("chain", chain.json()))
        val b = if (ex.requestMethod == "POST") body(ex) else JSONObject()
        when (p) {
            "/api/setup/new" -> return setupNew(ex, b)
            "/api/setup/dice" -> return setupDice(ex, b)
            "/api/setup/fingerprint" -> return setupFingerprint(ex, b)
            "/api/setup/restore" -> return setupRestore(ex, b)
            "/api/setup/watch" -> return setupWatch(ex, b)
            "/api/setup/jam" -> return setupJam(ex, b)
            "/api/unlock" -> return unlock(ex, b)
        }
        if (!authed(ex)) return reply(ex, 401, err("locked"))
        val view = viewOf(ex)
        // The BTC wallet the call is about: the one on screen (hot or watch-only).
        val sl = slot(if (view == JAM) HOT else view)
        when (p) {
            "/api/lock" -> { secret = null; token = null; roblo.locked(); return reply(ex, 200, ok()) }
            // The switch at the top (WalletModeSwitch): the wallet on screen, remembered for the next visit.
            "/api/wallets/select" -> {
                val v = b.getString("view")
                require(has(v)) { "There is no such wallet here yet." }
                saveCfg { it.put("view", v) }
                return reply(ex, 200, JSONObject().put("view", v))
            }
            "/api/jam" -> return reply(ex, 200, jamJson())
            "/api/jam/import" -> return jamImport(ex, b)
            "/api/fee" -> return reply(ex, 200, JSONObject().put("suggested", rpc.feeEstimate() ?: JSONObject.NULL))
            "/api/contacts" -> {
                if (ex.requestMethod == "POST") saveCfg { c ->
                    val list = c.optJSONArray("contacts") ?: JSONArray()
                    val keep = JSONArray((0 until list.length()).map { list.getJSONObject(it) }.filter { it.getString("address") != b.getString("address") })
                    if (!b.optBoolean("delete")) keep.put(JSONObject().put("name", b.getString("name").take(40)).put("address", b.getString("address").trim()))
                    c.put("contacts", keep)
                }
                return reply(ex, 200, cfg().optJSONArray("contacts") ?: JSONArray())
            }
            "/api/settings" -> {
                if (ex.requestMethod == "POST") saveCfg { c ->
                    for (k in listOf("streetDefault", "prices")) if (b.has(k)) c.put(k, b.getBoolean(k))
                    if (b.has("explorer")) c.put("explorer", b.getString("explorer").trimEnd('/'))
                }
                return reply(ex, 200, settingsJson(sl))
            }
            "/api/destinations" -> return reply(ex, 200, destinationsJson())
            "/api/destinations/add" -> {
                recheck(b)
                val since = if (b.isNull("since") || !b.has("since")) null else b.getLong("since")
                destinations.add(b.getString("text"), b.optString("label"), chosenType(b), since)
                return reply(ex, 200, destinationsJson())
            }
            "/api/destinations/remove" -> {
                val id = b.getString("id")
                require(coinjoin.live().none { coinjoin.destOf(it.poolId) == id }) { "A round still going sends its mixed outputs there: wait for it first." }
                destinations.remove(id); return reply(ex, 200, destinationsJson())
            }
            "/api/secret/words" -> {
                require(hasHot()) { "A watch-only wallet has no words." }
                val s = recheck(b)
                return reply(ex, 200, JSONObject().put("words", s.words.joinToString(" ")).put("passphrase", s.passphrase.isNotEmpty()))
            }
            // One password for the three wallets: the vault keeps the hot wallet's words (or none) and ROBLO's key.
            "/api/password" -> {
                val s = recheck(b)
                vault.store(s.words, s.passphrase, b.getString("newPassword"), s.robloKey)
                return reply(ex, 200, ok())
            }
            "/api/forget" -> return forget(ex, b, b.optString("wallet").ifEmpty { view })
        }
        when {
            p.startsWith("/api/coinjoin") -> {
                val hw = hot.wallet
                if (hw == null) return reply(ex, 200, JSONObject().put("enabled", coinjoin.enabled).put("blocker", coinjoinBlocker() ?: JSONObject.NULL)
                    .put("mine", JSONArray()).put("settings", cjSettingsJson()).put("destinations", destinationsJson()))
                return coinjoinRoute(ex, p, b, hw)
            }
            p.startsWith("/api/joinblaket") -> return joinblaketRoute(ex, p, b)
            p.startsWith("/api/ark") -> return arkRoute(ex, p, b)
            p.startsWith("/api/roblo/") -> return robloRoute(ex, p, b, view)
        }
        // The rest is about the BTC wallet on screen.
        require(view != JAM) { "The JoinMarket wallet is read-only: switch to the hot or the watch-only wallet." }
        val w = sl.wallet ?: return reply(ex, 409, err("No wallet yet."))
        when (p) {
            "/api/wallet" -> reply(ex, 200, walletJson(sl, w))
            // ACTIVITY · COINS · MINED · ADDRESSES (1.7.5): the addresses, asked only when that tab opens.
            "/api/addresses" -> {
                val newTr = b.optBoolean("taproot") && sl.walletTr != null
                val accounts = sl.wallets().map { x -> val (r, c) = x.book(); Triple(x === sl.walletTr, r, c) }
                val byTr = sl.wallets().associateBy { it === sl.walletTr }
                val slots = AddressBook.slots(accounts, newTr, NodeWallet.GAP)
                reply(ex, 200, AddressBook.json(slots, { s -> byTr.getValue(s.taproot).address(s.branch, s.index) },
                    { s -> "m/${purposeOf(byTr.getValue(s.taproot).type)}'/0'/0'/${s.branch}/${s.index}" }))
            }
            "/api/receive/next" -> {
                val rw = if (b.optString("type") == "p2tr") sl.walletTr ?: error("Unlock the wallet once to set up its Taproot addresses.") else w
                val (i, a) = rw.next(); reply(ex, 200, JSONObject().put("index", i).put("address", a).put("type", if (rw.type == ScriptType.P2TR) "p2tr" else "p2wpkh"))
            }
            "/api/send/prepare" -> {
                val chosen = b.optJSONArray("coins")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
                val amount = b.optLong("amount", 0).takeIf { it > 0 && !b.optBoolean("max") }
                // More recipients, as the app's SEND: one transaction pays them all.
                val extra = b.optJSONArray("extra")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }
                    .map { resolve(it.getString("to")) to it.optLong("amount", 0) } } ?: emptyList()
                review(ex, sl, planSend(sl, chosen, resolve(b.getString("to")), amount, b.getDouble("rate"), extra))
            }
            "/api/bump" -> review(ex, sl, Spend.bump(w, b.getString("txid"), b.getDouble("rate"), ours(sl), oursTypes(sl)).also { requireUnlocked(it) })
            "/api/cpfp" -> review(ex, sl, Spend.cpfp(w, b.getString("txid"), b.getDouble("rate"), allSpendable(sl)))
            // Cancel an unconfirmed send (RBF back to a fresh change address of this wallet).
            "/api/cancel" -> review(ex, sl, Spend.cancel(w, b.getString("txid"), b.optDouble("rate", 1.0), ours(sl), oursTypes(sl)) { t -> sl.walletFor(t) ?: w }
                .also { requireUnlocked(it) })
            "/api/send/confirm" -> {
                val d = drafts[b.getString("draft")] ?: error("This review is no longer open: prepare it again.")
                require(sl.isHot && draftSlot[d.id] == HOT) { "A watch-only wallet signs elsewhere: export the PSBT." }
                require(Spend.concern(d) == null || b.optBoolean("acceptFee")) { Spend.concern(d)!! }
                mixWarnings[d.id]?.let { m -> require(b.optBoolean("acceptMix")) { m } }
                requireUnlocked(d)
                val sec = recheck(b)
                val signed = Spend.sign(sec, d)
                val txid = w.broadcast(signed.rawHex).also { w.noteSent(it) }
                // A coin of a freed Kilojoin round went (released, or paid with): that round shows "releasing" until 6 deep.
                coinjoin.noteSpent(d.inputs.map { it.outpoint }, txid)
                // The perfect coin of a pool: its key goes with it, so the pool goes on by itself.
                runCatching { coinjoin.exactSigned(d.toAddress, d.amount, sec) }
                afterSent(sl, w, d)
                drafts.remove(d.id); mixWarnings.remove(d.id)
                reply(ex, 200, JSONObject().put("txid", txid))
            }
            "/api/psbt/export" -> {
                val d = drafts[b.getString("draft")] ?: error("This review is no longer open: prepare it again.")
                require(draftSlot[d.id] == sl.id) { "This review was made in the other wallet: prepare it again here." }
                require(Spend.concern(d) == null || b.optBoolean("acceptFee")) { Spend.concern(d)!! }
                mixWarnings[d.id]?.let { m -> require(b.optBoolean("acceptMix")) { m } }
                requireUnlocked(d)
                saveKeyOrigin(sl, b.optString("origin"))
                val psbt = Spend.psbt(w, d, b.optString("origin"))
                reply(ex, 200, JSONObject().put("psbt", Psbt.base64(psbt)))
            }
            "/api/psbt/import" -> {
                val d = drafts[b.getString("draft")] ?: error("This review is no longer open: prepare it again.")
                require(draftSlot[d.id] == sl.id) { "This review was made in the other wallet: prepare it again here." }
                val returned = runCatching { Psbt.decodeText(b.getString("psbt")) }.getOrElse { error("That is not a PSBT (base64 or hex).") }
                requireUnlocked(d)
                val signed = Spend.finishPsbt(w, d, returned, keyOrigin(sl))
                val txid = w.broadcast(signed.rawHex).also { w.noteSent(it) }
                afterSent(sl, w, d)
                drafts.remove(d.id); mixWarnings.remove(d.id)
                reply(ex, 200, JSONObject().put("txid", txid))
            }
            "/api/rescan" -> { Thread { sl.wallets().forEach { x -> runCatching { x.rescan(b.optInt("from", 0)) }; x.rescanOlder() } }.start(); reply(ex, 200, ok()) }
            else -> reply(ex, 404, err("not found"))
        }
    }

    // ------------------------------------------------------------------ 🤖 ROBLO (Roblosats, the app's ROBLO tab)

    /**
     * The wallet functions offered to the client, as the app: paying on-chain is always from the hot
     * wallet (its keys), whichever wallet is on screen; an address comes from the wallet on screen
     * ([robloAddressSlot]).
     */
    private fun robloFeatures(view: String): List<String> = buildList {
        if (hasHot()) add("walletPay")
        if (robloAddressSlot(view) != null) add("walletAddress")
    }

    /** Where ROBLO's addresses come from: the BTC wallet on screen; under 🫙 JAM (read-only), the hot wallet, else the watch-only one. */
    private fun robloAddressSlot(view: String): Slot? = when {
        view == WATCH && hasWatch() -> watch
        view == HOT && hasHot() -> hot
        view == JAM -> if (hasHot()) hot else if (hasWatch()) watch else null
        else -> null
    }

    private fun robloExplorer(): String = cfg().optString("explorer", "https://mempool.kilombino.com")

    /**
     * The client's files at /roblo/: index.html with the bridge's shim and the sandbox policy (only
     * this server may frame it), the rest as they are (public: the published client; any origin may
     * load them, since the sandboxed page has none).
     */
    private fun robloStatic(ex: HttpExchange, rel: String) {
        val h = ex.responseHeaders
        h.add("X-Content-Type-Options", "nosniff")
        h.add("Referrer-Policy", "no-referrer")
        if (rel.isEmpty() || rel == "index.html") {
            val unlocked = authed(ex) && roblo.isOpen
            val body = roblo.index(roblo.info(if (unlocked) robloFeatures(viewOf(ex)) else emptyList()), if (unlocked) robloExplorer() else "")
            h.add("Content-Type", "text/html; charset=utf-8")
            h.add("Cache-Control", "no-store")
            h.add("Content-Security-Policy", Roblo.CSP)
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
            return
        }
        val a = roblo.asset(rel) ?: return reply(ex, 404, err("not found"))
        h.add("Content-Type", a.second)
        h.add("Access-Control-Allow-Origin", "*")
        h.add("Cross-Origin-Resource-Policy", "cross-origin")
        h.add("Cache-Control", if (rel.startsWith("static/frontend/")) "public, max-age=604800, immutable" else "no-cache")
        ex.sendResponseHeaders(200, a.first.size.toLong()); ex.responseBody.use { it.write(a.first) }
    }

    /** The wallet request on screen, for the wallet page's sheet; null when none. */
    private fun robloRequestJson(): Any = when (val r = RobloWallet.request.value) {
        is RobloWallet.Request.Pay -> JSONObject().put("kind", "pay").put("uuid", r.uuid).put("address", r.address).put("sats", r.sats)
            .put("order", r.orderRef).put("feeHint", if (r.feeHint.isFinite() && r.feeHint > 0) r.feeHint else JSONObject.NULL)
        is RobloWallet.Request.Address -> JSONObject().put("kind", "address").put("uuid", r.uuid).put("purpose", r.purpose).put("order", r.orderRef)
        else -> JSONObject.NULL
    }

    private fun robloFinish(r: RobloWallet.Request, ok: Boolean, value: String) {
        RobloWallet.finish(r, ok, value)
        robloAddresses.remove(r.uuid)
        robloDrafts.entries.removeIf { it.value == r.uuid }
    }

    private fun robloRoute(ex: HttpExchange, p: String, b: JSONObject, view: String) {
        // Only the wallet's own page: a request from another site (or from the sandboxed client) is refused.
        val site = ex.requestHeaders.getFirst("Sec-Fetch-Site")
        if (site != null && site != "same-origin" && site != "none") return reply(ex, 403, err("not from this page"))
        val q = ex.requestURI.query.orEmpty()
        fun qp(k: String) = q.split('&').firstOrNull { it.startsWith("$k=") }?.substringAfter('=').orEmpty()
        try {
            when (p) {
                "/api/roblo/state" -> reply(ex, 200, JSONObject().put("tor", roblo.torSocks != null || roblo.lab).put("torUp", roblo.torUp())
                    .put("client", roblo.clientTag).put("lab", roblo.lab).put("open", roblo.isOpen)
                    .put("features", JSONArray(robloFeatures(view))).put("request", robloRequestJson())
                    .put("payFrom", if (hasHot()) HOT else JSONObject.NULL).put("addressFrom", robloAddressSlot(view)?.id ?: JSONObject.NULL))
                "/api/roblo/open" -> {
                    check(roblo.isOpen) { "Lock and unlock the wallet once to open Roblosats' storage." }
                    val id = roblo.open(robloFeatures(view)) { robloExplorer() }
                    reply(ex, 200, JSONObject().put("page", id).put("info", roblo.info(robloFeatures(view))).put("explorer", robloExplorer()))
                }
                "/api/roblo/call" -> reply(ex, 200, JSONObject().put("ok", roblo.call(b.getString("page"), b)))
                "/api/roblo/poll" -> reply(ex, 200, JSONObject().put("events", roblo.poll(qp("page"), 25_000)))
                "/api/roblo/request" -> reply(ex, 200, JSONObject().put("request", robloRequestJson()))
                "/api/roblo/cancel" -> {
                    RobloWallet.request.value?.takeIf { it.uuid == b.optString("uuid") }?.let { robloFinish(it, false, "cancelled") }
                    reply(ex, 200, ok())
                }
                // The coordinator's address and amount, fixed: only the fee (and, if wanted, the coins) are the user's.
                "/api/roblo/pay/prepare" -> {
                    val r = RobloWallet.request.value as? RobloWallet.Request.Pay ?: error("Roblosats is not asking for a payment now.")
                    require(r.uuid == b.optString("uuid")) { "This payment request is no longer open." }
                    // Always from the hot wallet, as the app (whichever wallet is on screen).
                    require(hasHot() && hot.wallet != null) { "Paying needs the hot wallet: pay from another wallet." }
                    val chosen = strs(b.optJSONArray("coins")).toSet()
                    val d = planSend(hot, chosen, RobloWallet.labMainnet(r.address), r.sats, b.getDouble("rate"))
                    robloDrafts[d.id] = r.uuid
                    review(ex, hot, d)
                }
                "/api/roblo/pay/confirm" -> {
                    val r = RobloWallet.request.value as? RobloWallet.Request.Pay ?: error("Roblosats is not asking for a payment now.")
                    val d = drafts[b.getString("draft")] ?: error("This review is no longer open: prepare it again.")
                    require(robloDrafts[d.id] == r.uuid) { "This review is not the one for Roblosats' payment." }
                    require(RobloWallet.draftMatches(r, d.toAddress, d.amount, (d.recipients.size - 1).coerceAtLeast(0))) {
                        "The prepared payment does not match the order: nothing will be signed."
                    }
                    require(hasHot() && draftSlot[d.id] == HOT) { "Paying needs the hot wallet: pay from another wallet." }
                    val w = hot.wallet ?: error("The hot wallet is not open yet.")
                    require(Spend.concern(d) == null || b.optBoolean("acceptFee")) { Spend.concern(d)!! }
                    mixWarnings[d.id]?.let { m -> require(b.optBoolean("acceptMix")) { m } }
                    requireUnlocked(d)
                    val sec = recheck(b)
                    val signed = Spend.sign(sec, d)
                    val txid = w.broadcast(signed.rawHex).also { w.noteSent(it) }
                    afterSent(hot, w, d)
                    drafts.remove(d.id); mixWarnings.remove(d.id)
                    robloFinish(r, true, txid)
                    reply(ex, 200, JSONObject().put("txid", txid))
                }
                // An address of this wallet for the client (payout, refund, bond return): a fresh one, shown with its path to accept.
                "/api/roblo/address" -> {
                    val r = RobloWallet.request.value as? RobloWallet.Request.Address ?: error("Roblosats is not asking for an address now.")
                    require(r.uuid == b.optString("uuid")) { "This address request is no longer open." }
                    val sl = robloAddressSlot(view) ?: error("This wallet can't give an address.")
                    val w = sl.wallet ?: error("The wallet is not open yet.")
                    val (i, a) = robloAddresses[r.uuid] ?: w.next().also { robloAddresses[r.uuid] = it }
                    reply(ex, 200, JSONObject().put("address", a).put("path", "m/${purposeOf(w.type)}'/0'/0'/0/$i").put("wallet", sl.id))
                }
                "/api/roblo/address/confirm" -> {
                    val r = RobloWallet.request.value as? RobloWallet.Request.Address ?: error("Roblosats is not asking for an address now.")
                    val a = robloAddresses[r.uuid]?.second ?: error("Show the address first.")
                    require(a == b.optString("address")) { "This is not the address shown." }
                    robloFinish(r, true, RobloWallet.labOut(a))
                    reply(ex, 200, ok())
                }
                else -> reply(ex, 404, err("not found"))
            }
        } catch (e: Roblo.Closed) {
            reply(ex, 410, err(e.message ?: "closed").put("closed", true))
        }
    }

    // ------------------------------------------------------------------ JoinBlaket (PAY THROUGH JOINBLAKET)

    /** Why this wallet can't pay through JoinBlaket at all (the app's rule: a spending wallet with bc1q addresses), or null. */
    private fun joinblaketBlocker(): String? = when {
        !hasHot() || walletFor(ScriptType.P2WPKH) == null -> JoinBlaket.NOT_SUPPORTED
        else -> null
    }

    /**
     * The coins a JoinBlaket payment may use: the ticked ones ([b] `coins`, coin control) or every
     * confirmed coin of the bc1q account not held elsewhere; the round picks among them. Second:
     * the ones of that same choice still unconfirmed (for "wait" instead of "no coin").
     */
    private fun jbCoins(w: NodeWallet, b: JSONObject): Pair<List<NodeWallet.Utxo>, List<NodeWallet.Utxo>> {
        val ticked = strs(b.optJSONArray("coins")).toSet()
        val locked = lockedAll()
        val pool = w.utxos().filter { it.outpoint !in locked && (ticked.isEmpty() || it.outpoint in ticked) }
        return pool.filter { it.confirmations > 0 } to pool.filter { it.confirmations <= 0 }
    }

    /** What a payment to [b] `to` of `amount` needs before the password is asked; throws with the reason. */
    private fun jbValidate(b: JSONObject): Triple<NodeWallet, String, Long> {
        joinblaketBlocker()?.let { error(it) }
        require(joinblaket.torSocks != null) { JoinBlaket.NO_TOR }
        check(!joinblaket.running) { JoinBlaket.BUSY }
        require((b.optJSONArray("extra")?.length() ?: 0) == 0) { "One recipient only: JoinBlaket pays one address per CoinJoin." }
        val to = resolve(b.optString("to")).trim()
        require(joinblaket.destinationScript(to) != null) { JoinBlaket.ONLY_PLAIN }
        val amount = b.optLong("amount", 0)
        require(amount > 0) { com.kilombino.pyblockwatch.joinblaket.TakerText.fill(com.kilombino.pyblockwatch.joinblaket.TakerText.INVALID_REQUEST, "the amount must be above zero") }
        return Triple(walletFor(ScriptType.P2WPKH)!!, to, amount)
    }

    private fun joinblaketRoute(ex: HttpExchange, p: String, b: JSONObject) {
        when (p) {
            // The market block of SEND (makers with a bond, minimum, maximum, the cost for the typed amount), and the round going.
            "/api/joinblaket" -> reply(ex, 200, joinblaket.marketJson(b.optLong("amount", 0), b.optDouble("rate", 1.0).takeIf { it > 0 } ?: 1.0)
                .put("torUp", joinblaket.torSocks != null && joinblaket.torUp())
                .put("blocker", joinblaketBlocker() ?: JSONObject.NULL)
                .put("round", joinblaket.viewJson() ?: JSONObject.NULL))
            "/api/joinblaket/round" -> reply(ex, 200, JSONObject().put("round", joinblaket.viewJson() ?: JSONObject.NULL))
            // Before the password, as the app before the fingerprint: a coin the makers will take for the PoDLE.
            "/api/joinblaket/precheck" -> {
                val (w, _, amount) = jbValidate(b)
                val (coins, unconfirmed) = jbCoins(w, b)
                joinblaket.precheck(coins, unconfirmed, amount)?.let { error(it) }
                reply(ex, 200, ok())
            }
            "/api/joinblaket/start" -> {
                val (w, to, amount) = jbValidate(b)
                val (coins, unconfirmed) = jbCoins(w, b)
                joinblaket.precheck(coins, unconfirmed, amount)?.let { error(it) }
                val sec = recheck(b)
                val rate = b.optDouble("rate", 1.0).takeIf { it > 0 } ?: 1.0
                joinblaket.start(sec, w, coins, to, amount, rate, rpc.height(), sweep = b.optBoolean("sweep", false))
                reply(ex, 200, JSONObject().put("round", joinblaket.viewJson() ?: JSONObject.NULL))
            }
            "/api/joinblaket/answer" -> { joinblaket.answer(b.optBoolean("yes")); reply(ex, 200, ok()) }
            "/api/joinblaket/cancel" -> { joinblaket.cancel(); reply(ex, 200, ok()) }
            "/api/joinblaket/dismiss" -> { joinblaket.dismiss(); reply(ex, 200, ok()) }
            else -> reply(ex, 404, err("not found"))
        }
    }

    // ------------------------------------------------------------------ ark

    private fun strs(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }

    private fun arkBlocker(): String? = if (!hasHot())
        "Ark needs a wallet that can sign here: it runs with this wallet's words, and a watch-only wallet has none." else null

    private fun arkJson(): JSONObject {
        val a = ark
        val o = JSONObject().put("enabled", a.enabled).put("activating", a.activating).put("running", a.running)
            .put("hasWords", a.hasWords).put("error", a.lastError ?: JSONObject.NULL).put("chain", a.chain)
            .put("blocker", arkBlocker() ?: JSONObject.NULL).put("server", ArkEngine.SERVER).put("esplora", ArkEngine.ESPLORA)
            .put("limits", JSONObject().put("lifetime", ArkEngine.VTXO_LIFETIME_BLOCKS).put("minBoard", ArkEngine.MIN_BOARD_SAT)
                .put("boardConfs", ArkEngine.BOARD_CONFIRMATIONS).put("maxVtxo", ArkEngine.MAX_VTXO_SAT)
                .put("maxLightning", ArkEngine.MAX_LIGHTNING_SAT).put("minOutput", ArkEngine.MIN_OUTPUT_SAT)
                .put("warnBlocks", ArkEngine.EXPIRY_WARN_BLOCKS))
        if (!a.enabled && !a.activating) { o.put("nodeProblem", a.nodeProblem(rpc) ?: JSONObject.NULL); return o }
        if (!a.running) {
            val known = a.state().optInt("nearest_expiry_height", 0)
            val tip = runCatching { rpc.height() }.getOrNull()
            if (known > 0 && tip != null) o.put("expiry", known - tip).put("expiryStale", true)
            return o
        }
        val b = runCatching { a.balance() }.getOrElse { return o.put("error", it.message) }
        o.put("balance", JSONObject().put("spendable", b.spendable).put("pendingBoard", b.pendingBoard).put("pendingRound", b.pendingRound)
            .put("needsRefresh", b.needsRefresh).put("pendingExit", b.pendingExit).put("onchainConfirmed", b.onchainConfirmed)
            .put("onchainPending", b.onchainPending).put("lightningPending", b.lightningPending).put("refused", b.refused))
        a.blocksToNearestExpiry()?.let { o.put("expiry", it) }
        val arkTip = a.tip(); val nodeTip = runCatching { rpc.height() }.getOrNull()
        o.put("tip", arkTip ?: JSONObject.NULL).put("nodeTip", nodeTip ?: JSONObject.NULL)
        // With Esplora as its chain source the engine could be shown another chain than the node's.
        if (arkTip != null && nodeTip != null && kotlin.math.abs(arkTip - nodeTip) > 3) o.put("tipMismatch",
            "The Ark engine's chain source (block $arkTip) and your node (block $nodeTip) disagree. One of them is behind or not telling the whole story: wait before moving Ark funds, and check your node.")
        o.put("activity", JSONArray(runCatching { a.activity() }.getOrDefault(emptyList()).take(40).map { it.json() }))
        o.put("exits", JSONArray(a.exits().let { list -> val lost = if (list.isEmpty()) emptySet() else a.lostExits()
            list.map { e -> JSONObject().put("vtxo", e.vtxo).put("type", e.type).put("claimableHeight", e.claimableHeight ?: JSONObject.NULL)
                .put("tip", e.tip ?: JSONObject.NULL).put("lost", e.vtxo in lost) } }))
        return o
    }

    private fun estimateJson(e: ArkEngine.Estimate?) = e?.json() ?: err("Could not estimate the cost. Check the destination and the amount.")

    private fun arkRoute(ex: HttpExchange, p: String, b: JSONObject) {
        val a = ark
        if (p == "/api/ark") return reply(ex, 200, arkJson())
        arkBlocker()?.let { error(it) }
        if (p == "/api/ark/activate") {
            require(b.optBoolean("accept")) { "Read the warnings and tick the box first." }
            val s = recheck(b)
            val useNode = b.optString("chain", "node") == "node"
            if (useNode) a.nodeProblem(rpc)?.let { error(it) }
            val tip = runCatching { rpc.height() }.getOrNull() ?: error("The node did not answer.")
            val created = cfg().optInt("createdHeight", 0)
            val birthday = minOf(tip, if (created > 0) created else ArkEngine.ARK_EPOCH_HEIGHT)
            // Creating can take a while (the deposit's past is looked up): it goes on in the background.
            Thread { runCatching { a.activate(s, useNode, birthday) }.onFailure { System.err.println("Ark activation failed: ${it.message}") } }.start()
            return reply(ex, 200, ok())
        }
        require(a.enabled) { "Activate Ark first." }
        val to = b.optString("to").trim()
        val amount = b.optLong("amount", 0).takeIf { it > 0 }
        val coins = strs(b.optJSONArray("coins"))
        when (p) {
            "/api/ark/sync" -> { a.syncOnchain(); reply(ex, 200, arkJson()) }
            "/api/ark/address" -> reply(ex, 200, JSONObject().put("address", if (b.optString("kind") == "deposit") a.onchainAddress() else a.arkAddress()))
            "/api/ark/invoice" -> reply(ex, 200, JSONObject().put("invoice", a.lightningInvoice(amount ?: error("Type the amount in sats first."))))
            "/api/ark/invoice/state" -> reply(ex, 200, JSONObject().put("state", a.lightningReceiveState(b.getString("invoice")) ?: JSONObject.NULL))
            "/api/ark/offer" -> reply(ex, 200, JSONObject().put("offer", a.reusableOffer("Kilowallet", amount)))
            "/api/ark/offer/disable" -> { a.disableOffer(); reply(ex, 200, ok()) }
            "/api/ark/fees" -> reply(ex, 200, a.onchainFeeRates()?.let { JSONObject().put("fast", it.fast).put("regular", it.regular).put("slow", it.slow) } ?: JSONObject())
            "/api/ark/coins" -> reply(ex, 200, JSONArray((if (b.optBoolean("deposit")) a.depositCoins() else a.arkCoins()).map { c ->
                JSONObject().put("id", c.id).put("amount", c.amount).put("note", c.note).put("refused", c.id in a.rejected()) }))
            "/api/ark/estimate" -> {
                val fromDeposit = b.optBoolean("fromDeposit")
                val e = when (b.optString("kind")) {
                    "lnreceive" -> a.estimateLightningReceive(amount ?: error("Type the amount in sats first."))
                    "board" -> {
                        val rate = b.optDouble("rate", Double.NaN).takeIf { !it.isNaN() }
                        val avail = a.balance().onchainConfirmed
                        val netFee = rate?.let { runCatching { a.estimateBoardNetworkFee(it, amount == null) }.getOrNull() }
                        val target = amount ?: (avail - (netFee ?: 0))
                        if (target < ArkEngine.MIN_BOARD_SAT) ArkEngine.Estimate(0, 0, 0, false, "", "Moving into Ark needs at least ${ArkEngine.MIN_BOARD_SAT} sats confirmed in the deposit.")
                        else feeQueryBoard(a, target)?.let { it.copy(note = it.note + (netFee?.let { f -> " Plus the network fee of the move: about $f sats, paid from the deposit." } ?: "")) }
                    }
                    "renew" -> if (coins.isEmpty()) a.estimateRenew() else a.estimateRenewCoins(coins)
                    "exit" -> a.estimateExit()
                    else -> when {
                        to.isEmpty() -> error("Type where to send.")
                        b.optBoolean("choose") && coins.isEmpty() -> ArkEngine.Estimate(0, 0, 0, false, "", "Tick the coins to spend.")
                        b.optBoolean("choose") && fromDeposit -> a.estimateDepositCoins(to, amount, coins)
                        b.optBoolean("choose") && to.startsWith("ark1", true) ->
                            if (amount == null) ArkEngine.Estimate(0, 0, 0, false, "", "Enter the amount to pay.") else a.estimateArkCoins(to, amount, coins)
                        b.optBoolean("choose") && to.startsWith("ln", true) -> ArkEngine.Estimate(0, 0, 0, false, "",
                            "Choosing coins works for Ark payments and withdrawals to an XBT address. Lightning payments pick their coins themselves.")
                        b.optBoolean("choose") && amount != null -> ArkEngine.Estimate(0, 0, 0, false, "", "Chosen Ark coins leave whole: leave the amount empty.")
                        b.optBoolean("choose") -> a.estimateWithdrawCoins(to, coins)
                        fromDeposit -> a.estimateDepositSend(to, amount)
                        else -> a.estimateSend(to, amount)?.let { q ->
                            // The engine quotes a cost without looking at the balance: say so before a review.
                            val have = runCatching { a.balance().spendable }.getOrNull()
                            if (q.problem == null && have != null && q.total > have) q.copy(problem = "That needs ${q.total} sats in total and you have $have spendable in Ark.") else q
                        }
                    }
                }
                reply(ex, 200, estimateJson(e))
            }
            "/api/ark/send" -> {
                recheck(b)
                val approved = b.optLong("approved", 0).takeIf { it > 0 } ?: error("Review the cost first.")
                val fromDeposit = b.optBoolean("fromDeposit")
                val r = when {
                    coins.isNotEmpty() && fromDeposit -> a.sendDepositCoins(to, amount, coins)
                    coins.isNotEmpty() && to.startsWith("ark1", true) && amount != null -> a.sendArkCoins(to, amount, approved, coins)
                    coins.isNotEmpty() -> a.withdrawCoins(to, coins)
                    fromDeposit -> a.sendFromDeposit(to, amount)
                    else -> a.send(to, amount, approved)
                }.ifBlank { "Sent." }
                reply(ex, 200, JSONObject().put("message", r))
            }
            "/api/ark/board" -> {
                recheck(b)
                val rate = b.optDouble("rate", Double.NaN).takeIf { !it.isNaN() }
                require(rate == null || rate in 0.1..10_000.0) { "Fee rate: 0.1 to 10 000 sat/vB." }
                require(amount == null || amount >= ArkEngine.MIN_BOARD_SAT) { "Minimum to move into Ark: ${ArkEngine.MIN_BOARD_SAT} sats." }
                a.board(amount, rate)
                reply(ex, 200, JSONObject().put("message", "Moving into Ark. It becomes spendable after ${ArkEngine.BOARD_CONFIRMATIONS} confirmations."))
            }
            "/api/ark/renew" -> {
                recheck(b)
                val chosen = coins.ifEmpty { a.arkCoins().map { it.id } }
                require(chosen.isNotEmpty()) { "You have no Ark coins to renew." }
                reply(ex, 200, JSONObject().put("message", a.renewSkippingRejected(chosen)))
            }
            "/api/ark/exit/start" -> {
                require(b.optString("confirm") == "EXIT") { "Type EXIT to confirm." }
                recheck(b)
                reply(ex, 200, JSONObject().put("message", "Emergency exit started: " + a.startExitAll()))
            }
            "/api/ark/exit/claim" -> { recheck(b); reply(ex, 200, JSONObject().put("message", a.claimExits(to))) }
            "/api/ark/log" -> reply(ex, 200, JSONObject().put("log", a.engineLogTail() ?: ""))
            else -> reply(ex, 404, err("not found"))
        }
    }

    /**
     * Moving [sats] into Ark. The server's quote leaves out what Paperclip documents: boarding costs
     * the greater of the quote or 1 000 sats (the anchor) plus a separate 1 000-sat miner fee.
     */
    private fun feeQueryBoard(a: ArkEngine, sats: Long): ArkEngine.Estimate? = runCatching {
        val r = JSONObject(a.call("GET", "/fees/board?amount_sat=$sats"))
        val fee = maxOf(r.optLong("fee_sat"), 1_000L) + 1_000L
        ArkEngine.Estimate(sats - fee, fee, sats, false, "Anchor and miner fee of the recovery transaction.")
    }.getOrNull()

    // ------------------------------------------------------------------ coinjoin

    /** Coins a normal send may use: not promised to a coinjoin round. */
    private fun spendable(w: NodeWallet): List<NodeWallet.Utxo> {
        val locked = lockedAll()
        return w.utxos().filter { it.outpoint !in locked }
    }

    /** Every account's spendable coins (a hot wallet's bc1q and bc1p), biggest first. */
    private fun allSpendable(sl: Slot): List<NodeWallet.Utxo> = sl.wallets().flatMap { spendable(it) }.sortedByDescending { it.value }

    /** Coins a send or a pool must not touch: promised to a coinjoin round or to the JoinBlaket payment going. */
    private fun lockedAll(): Set<String> = coinjoin.lockedOutpoints() + joinblaket.lockedOutpoints()

    private fun requireUnlocked(d: Spend.Draft) {
        val locked = lockedAll()
        require(d.inputs.none { it.outpoint in locked }) { "A coin of this send is in a coinjoin round right now: leave the pool first, or pick other coins." }
    }

    /** Mixed: an output of one of this server's rounds, or (0.11.2) a coin whose transaction is a Kilojoin round. */
    private fun isMixed(sl: Slot, u: NodeWallet.Utxo, mixed: Set<String>): Boolean {
        val owner = sl.walletOf(u)
        return owner.script(u.branch, u.index).toHex() in mixed || coinjoin.mixedOnChain(u.txid, u.vout, owner.name)
    }

    /**
     * A send, with coins in a live round left out. Without coin control, unmixed coins are
     * tried first, so a mixed coin is never pulled in with others unless nothing else covers it.
     */
    private fun planSend(sl: Slot, chosen: Set<String>, to: String, amount: Long?, rate: Double,
                         extra: List<Pair<String, Long>> = emptyList()): Spend.Draft {
        val w = sl.wallet ?: error("This wallet is not open yet.")
        val locked = lockedAll()
        require(chosen.none { it in locked }) { "A chosen coin is in a coinjoin round right now." }
        val coins = allSpendable(sl)
        // The payment that makes a perfect coin: its change goes to the pool's account, like the coin.
        val changeTo = runCatching { coinjoin.exactType(Spend.addressOf(com.kilombino.pyblockwatch.crypto.Address.decodeToScriptPubKey(to))) }
            .getOrNull()?.let { sl.walletFor(it) } ?: w
        if (chosen.isEmpty() && amount != null) {
            val mixed = coinjoin.mixedScripts()
            val plain = coins.filter { !isMixed(sl, it, mixed) }
            if (plain.size in 1 until coins.size) runCatching { return Spend.plan(w, plain, chosen, to, amount, rate, changeTo, extra) }
        }
        return Spend.plan(w, coins, chosen, to, amount, rate, changeTo, extra)
    }

    /** A warning when the send would undo a mix: a mixed coin spent with others ties them together again. */
    private fun mixWarning(sl: Slot, d: Spend.Draft): String? {
        val mixed = coinjoin.mixedScripts()
        if (d.cpfpParent != null || d.replaces != null) return null
        val nMixed = d.inputs.count { isMixed(sl, it, mixed) }
        return when {
            nMixed > 0 && d.inputs.size > nMixed -> "You are spending mixed and unmixed coins together: anyone can link them again, which undoes the coinjoin."
            nMixed > 1 -> "You are spending several mixed coins together: they become linked to each other."
            nMixed > 0 && d.change > 0 -> "Spending part of a mixed coin leaves change that is tied to this payment."
            else -> null
        }
    }

    /** Only a hot wallet of native SegWit coins can join (the app's rule): every input and output must look alike. */
    private fun coinjoinBlocker(): String? = when {
        !hasHot() -> "Coinjoin needs a wallet that can sign here: a watch-only wallet can't prove it owns a coin or sign the round."
        walletFor(ScriptType.P2WPKH) == null && walletFor(ScriptType.P2TR) == null ->
            "Coinjoin needs native SegWit (bc1q) or Taproot (bc1p) addresses: every coin and output in a round must look the same, or yours would stand out."
        else -> null
    }

    /** The coins a create/join asks for: `coins` (a list) or the older single `coin`. */
    /** The account a pool of [t] uses, or why there is none. */
    private fun cjWallet(t: ScriptType): NodeWallet = walletFor(t)
        ?: error(if (t == ScriptType.P2TR) "This wallet has no Taproot (bc1p) account yet: unlock it once to set it up." else "This wallet has no native SegWit (bc1q) coins.")

    private fun cjCoins(w: NodeWallet, b: JSONObject): List<NodeWallet.Utxo> {
        val ops = b.optJSONArray("coins")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: listOf(b.getString("coin"))
        require(ops.isNotEmpty() && ops.toSet().size == ops.size) { "Pick each coin once." }
        return ops.map { cjCoin(w, it) }
    }

    private fun cjCoin(w: NodeWallet, outpoint: String): NodeWallet.Utxo {
        require(outpoint !in lockedAll()) { "That coin is already in a round." }
        val u = w.utxos().firstOrNull { it.outpoint == outpoint } ?: error("That coin is gone: reload the page.")
        require(u.confirmations > 0) { "Pick a confirmed coin." }
        return u
    }

    private fun coinjoinRoute(ex: HttpExchange, p: String, b: JSONObject, w: NodeWallet) {
        val post = ex.requestMethod == "POST"
        when (p) {
            "/api/coinjoin" -> reply(ex, 200, coinjoinJson(w))
            "/api/coinjoin/enable" -> {
                coinjoin.setSetting("enabled", b.optBoolean("on", true))
                // "Open without notifications" (as the app since 1.2.5): the tab, but no word about new pools.
                if (b.has("notify")) coinjoin.setSetting("notify_new_pools", b.getBoolean("notify"))
                reply(ex, 200, coinjoinJson(w))
            }
            "/api/coinjoin/events" -> reply(ex, 200, JSONArray(coinjoin.events.map { eventJson(it) }))
            // Settings → Kilojoin relays: {relays: [...]} (the whole list, in order) or {reset: true}; GET reads it.
            "/api/coinjoin/relays" -> {
                if (post) {
                    if (b.optBoolean("reset")) coinjoin.setRelays(com.kilombino.pyblockwatch.coinjoin.KjRelays.DEFAULTS)
                    else {
                        val a = b.getJSONArray("relays")
                        require(a.length() in 1..com.kilombino.pyblockwatch.coinjoin.KjRelays.MAX_LIST) { "1 to ${com.kilombino.pyblockwatch.coinjoin.KjRelays.MAX_LIST} relays" }
                        coinjoin.setRelays((0 until a.length()).map { i ->
                            com.kilombino.pyblockwatch.coinjoin.KjRelays.normalize(a.getString(i)) ?: throw IllegalArgumentException("Not a relay address: wss://host or a .onion address.")
                        })
                    }
                }
                reply(ex, 200, relaysJson())
            }
            // Connects to one relay and asks it for pools, as the wallet would (through Tor for a .onion).
            "/api/coinjoin/relays/check" -> {
                val u = com.kilombino.pyblockwatch.coinjoin.KjRelays.normalize(b.getString("url")) ?: throw IllegalArgumentException("Not a relay address: wss://host or a .onion address.")
                val c = com.kilombino.pyblockwatch.coinjoin.KjRelays.check(u)
                reply(ex, 200, JSONObject().put("url", u).put("ok", c.ok == true).put("seconds", c.seconds).put("error", c.error ?: JSONObject.NULL))
            }
            "/api/coinjoin/settings" -> {
                if (post) {
                    for (k in listOf("notify_new_pools", "auto_sign")) if (b.has(k)) coinjoin.setSetting(k, b.getBoolean(k))
                    if (b.has("telegram_token")) coinjoin.setSetting("telegram_token", b.getString("telegram_token").trim())
                    if (b.has("telegram_chat")) coinjoin.setSetting("telegram_chat", b.getString("telegram_chat").trim())
                }
                reply(ex, 200, cjSettingsJson())
            }
            "/api/coinjoin/telegram/test" -> {
                require(coinjoin.settings().optString("telegram_token").isNotEmpty() && coinjoin.settings().optString("telegram_chat").isNotEmpty()) {
                    "Save the bot token and your chat id first."
                }
                val r = coinjoin.telegram("Kilowallet: test message. Coinjoin pool events will arrive here.")
                reply(ex, if (r.isSuccess) 200 else 400, if (r.isSuccess) ok() else err(r.exceptionOrNull()?.message ?: "failed"))
            }
            else -> {
                require(coinjoin.enabled) { "Turn coinjoin on first." }
                coinjoinBlocker()?.let { error(it) }
                coinjoinAction(ex, p, b, w)
            }
        }
    }

    private fun coinjoinAction(ex: HttpExchange, p: String, b: JSONObject, w: NodeWallet) {
        when (p) {
            "/api/coinjoin/pools" -> {
                val list = runCatching { coinjoin.fetchPools() }.getOrElse { error("Could not reach the relay: ${it.message}") }
                pools = list
                reply(ex, 200, JSONArray(list.map { termsJson(it) }))
            }
            "/api/coinjoin/create" -> {
                val rate = b.optDouble("feeRate", 0.0)
                val maxPeers = b.optInt("maxPeers", 5); val minPeers = b.optInt("minPeers", 2); val hours = b.optInt("hours", 6)
                require(rate in 1.0..500.0) { "Fee: 1 to 500 sat/vB." }
                require(maxPeers in Protocol.MIN_PEERS..Protocol.MAX_PEERS) { "Most people: ${Protocol.MIN_PEERS} to ${Protocol.MAX_PEERS}." }
                require(minPeers in Protocol.MIN_PEERS..maxPeers) { "Fewest people: ${Protocol.MIN_PEERS} to $maxPeers (the most)." }
                require(hours in 1..72) { "Open for 1 to 72 hours." }
                val maxInputs = b.optInt("maxInputs", 1)
                require(maxInputs in 1..Protocol.MAX_INPUTS) { "Coins per person: 1 to ${Protocol.MAX_INPUTS}." }
                // A payment from SEND (as the app since 1.2.7): its recipients, each with its amount.
                val pay = b.optJSONArray("pay")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("to").trim() to it.getLong("amount") } }
                val payV5 = pay != null && b.optBoolean("paymentPool")
                val check = pay?.let { CoinjoinPay.check(it, walletFor(ScriptType.P2TR) != null) }
                if (check != null) require(if (payV5) check.paymentOk else check.ok) { check.reason ?: "These payments can't go through one pool." }
                val type = check?.type ?: if (b.optString("script") == "p2tr") ScriptType.P2TR else ScriptType.P2WPKH
                val pw = cjWallet(type)
                val us = cjCoins(pw, b)
                require(us.size <= maxInputs) { "At most $maxInputs coin(s) per person in this pool." }
                // v5: the payments' total split for the others, the outputs asked for when it splits evenly, else one.
                val split = if (payV5) Protocol.v5Split(check!!.amounts.sum(), b.optInt("outputs", 1)) else null
                val outputs = split?.second ?: if (pay != null) pay.size else b.optInt("outputs", 1)
                require(outputs in 1..Protocol.MAX_OUTPUTS) { "Mixed outputs per person: 1 to ${Protocol.MAX_OUTPUTS}." }
                // From your coins (the app's default since 1.2.7): the amount worked out so they go in with no change.
                val fromCoins = pay == null && b.optBoolean("fromCoins")
                val amount = when {
                    split != null -> split.first
                    pay != null -> check!!.amount
                    fromCoins -> CoinjoinTx.noChangeAmount(us.sumOf { it.value }, us.size, rate, pw.type, outputs) ?: error("These coins don't even cover the fee.")
                    else -> b.optLong("amount", 0)
                }
                require(amount in Protocol.TEST_MIN_AMOUNT..Protocol.MAX_AMOUNT) {
                    if (fromCoins) "These coins make ${amount.coerceAtLeast(0)} sats per output: a pool takes ${Protocol.TEST_MIN_AMOUNT} to ${Protocol.MAX_AMOUNT} sats (1 BTC) per output."
                    else "Amount per output: ${Protocol.TEST_MIN_AMOUNT} to ${Protocol.MAX_AMOUNT} sats (1 BTC)."
                }
                // The minimum is per person in all, amount × outputs (the app since 1.2.7): below it a pool is only a test.
                require(amount * outputs >= Protocol.MIN_AMOUNT) {
                    "$amount × $outputs = ${amount * outputs} sats each: a pool takes at least ${Protocol.MIN_AMOUNT} each in all."
                }
                val payments = if (payV5) check!!.amounts else emptyList()
                // What our seat puts in, over how many outputs of ours (the payments, for a payment pool's creator).
                val mixTotal = amount * outputs
                val ourOutputs = if (payV5) payments.size else outputs
                require(CoinjoinTx.changeOf(us.sumOf { it.value }, mixTotal, rate, us.size, pw.type, ourOutputs) != null) { "These coins are too small for this pool." }
                val s = recheck(b)
                val dest = if (pay != null) null else b.optString("dest").ifEmpty { null }
                val mixes = check?.scripts ?: dest?.let { coinjoin.destScripts!!(it, pw.type, outputs) }
                val st = coinjoin.create(s, pw, us, amount, rate, minPeers, maxPeers, hours, b.optString("poolPassword"), maxInputs, outputs, mixes, payments,
                    async = b.optBoolean("async"))
                if (pay != null) coinjoin.rememberDest(st.poolId, Coinjoin.PAY)
                dest?.let { coinjoin.rememberDest(st.poolId, it, destinations.get(it).which()) }
                reply(ex, 200, JSONObject().put("pool", st.poolId).put("amount", amount).put("outputs", outputs))
            }
            // Whether SEND's recipients can be paid through a pool, and how (the app's rule).
            "/api/coinjoin/pay/check" -> {
                val a = b.getJSONArray("recipients")
                val r = (0 until a.length()).map { a.getJSONObject(it) }.map { it.optString("to").trim() to it.optLong("amount", 0) }
                val c = CoinjoinPay.check(r, walletFor(ScriptType.P2TR) != null)
                reply(ex, 200, JSONObject().put("ok", c.ok).put("paymentOk", c.paymentOk).put("any", c.any).put("reason", c.reason ?: JSONObject.NULL)
                    .put("type", c.type?.let { Protocol.scriptName(it) } ?: JSONObject.NULL).put("amount", c.amount)
                    .put("amounts", JSONArray(c.amounts)).put("total", c.amounts.sum()))
            }
            "/api/coinjoin/join" -> {
                val id = b.getString("pool")
                val t = pools.firstOrNull { it.id == id }
                    ?: runCatching { coinjoin.fetchPools() }.getOrNull()?.also { pools = it }?.firstOrNull { it.id == id }
                    ?: error("That pool is no longer open.")
                require(!t.private || b.optString("poolPassword").isNotEmpty()) { "Type the pool's password first." }
                val pw = cjWallet(t.script)
                val us = cjCoins(pw, b)
                require(CoinjoinTx.change(us.sumOf { it.value }, t.amount, t.feeRate, us.size, t.script, t.outputs) != null) { "These coins are too small for this pool." }
                val s = recheck(b)
                val dest = b.optString("dest").ifEmpty { null }
                val mixes = dest?.let { coinjoin.destScripts!!(it, pw.type, t.outputs) }
                coinjoin.join(s, pw, us, t, b.optString("poolPassword"), mixes)
                dest?.let { coinjoin.rememberDest(t.id, it, destinations.get(it).which()) }
                reply(ex, 200, ok())
            }
            // The unused addresses of a destination the mixed outputs would take now, one per output, with their paths.
            "/api/coinjoin/dest/preview" -> {
                val d = destinations.get(b.getString("dest"))
                val t = if (b.optString("script") == "p2tr") ScriptType.P2TR else ScriptType.P2WPKH
                require(d.type == t) { "${d.label} has no addresses of this pool's type." }
                val n = b.optInt("outputs", 1)
                require(n in 1..Protocol.MAX_OUTPUTS) { "Mixed outputs per person: 1 to ${Protocol.MAX_OUTPUTS}." }
                reply(ex, 200, JSONArray(destinations.preview(d, n, coinjoin.heldScripts()).map { it.json() }))
            }
            // A round going to another wallet: the real addresses of its mixed outputs, with their paths.
            "/api/coinjoin/round/addresses" -> {
                val st = coinjoin.session(b.getString("pool")).state
                val id = coinjoin.destOf(st.poolId) ?: error("This round's mixed outputs come to this wallet.")
                val d = destinations.list().firstOrNull { it.id == id } ?: error("That wallet is not a destination here any more.")
                reply(ex, 200, JSONArray(destinations.describe(d, st.mixScripts).map { it.json() }))
            }
            "/api/coinjoin/close" -> { coinjoin.session(b.getString("pool")).requestClose(); reply(ex, 200, ok()) }
            "/api/coinjoin/vote" -> { coinjoin.session(b.getString("pool")).vote(b.getBoolean("accept")); reply(ex, 200, ok()) }
            // The txid the page showed (1.8.6): only that transaction is signed, and only in its time to sign.
            "/api/coinjoin/sign" -> { coinjoin.sign(recheck(b), b.getString("pool"), b.optString("txid").ifEmpty { null }); reply(ex, 200, ok()) }
            "/api/coinjoin/leave" -> { coinjoin.session(b.getString("pool")).leave(); reply(ex, 200, ok()) }
            // RELEASE MY COIN (the app's 1.8.0): an hour after the time to sign of a v6 round signed but stuck, its coins
            // stop being held here (PoolSession.release, which keeps that hour); with "move", also a new address of this
            // wallet of the pool's type, for SEND to move them there in a transaction of their own (all of them, RBF).
            "/api/coinjoin/release" -> {
                val id = b.getString("pool")
                val st = coinjoin.session(id).state
                require(st.freedAt > 0 || coinjoin.release(id)) { "That round can't be released yet." }
                val o = ok().put("coins", JSONArray(st.seat.coins.map { it.outpoint }))
                if (b.optBoolean("move")) {
                    val rw = walletFor(st.terms.script) ?: error("This wallet has no addresses of this pool's type.")
                    // One address per round, kept while the server runs: asking again does not skip another one.
                    val a = releaseTo.getOrPut(id) { Spend.addressOf(rw.reserveReceive().second) }
                    o.put("address", a)
                }
                reply(ex, 200, o)
            }
            "/api/coinjoin/remove" -> { coinjoin.remove(b.getString("pool")); reply(ex, 200, ok()) }
            // The perfect coin for a pool: a payment to a fresh address of this wallet nobody has seen.
            "/api/coinjoin/exact" -> {
                // Of the pool's type, whatever coins pay for it.
                val t = if (b.optString("script") == "p2tr") ScriptType.P2TR else ScriptType.P2WPKH
                val (i, script) = cjWallet(t).reserveReceive()
                val address = Spend.addressOf(script)
                // What to do once it confirms: join that pool, or open the one being set up.
                val after = b.optJSONObject("after")
                if (after != null && b.optLong("exact", 0) > 0) {
                    val c = after.optJSONObject("create")
                    if (c != null) {
                        require(c.optLong("amount") in Protocol.TEST_MIN_AMOUNT..Protocol.MAX_AMOUNT &&
                            c.optLong("amount") * c.optInt("outputs", 1) >= Protocol.MIN_AMOUNT && c.optDouble("feeRate") in 1.0..500.0 &&
                            c.optInt("maxPeers") in Protocol.MIN_PEERS..Protocol.MAX_PEERS && c.optInt("minPeers") in Protocol.MIN_PEERS..c.optInt("maxPeers") &&
                            c.optInt("hours") in 1..72 && c.optInt("maxInputs", 1) in 1..Protocol.MAX_INPUTS &&
                            c.optInt("outputs", 1) in 1..Protocol.MAX_OUTPUTS) { "Check the pool's settings." }
                    }
                    val dest = b.optString("dest").ifEmpty { null }
                    dest?.let { require(destinations.get(it).type == t) { "That destination has no addresses of this pool's type." } }
                    coinjoin.expectExact(address, Coinjoin.AfterExact(t, i, b.getLong("exact"),
                        after.optString("pool").ifEmpty { null }, after.optString("poolPassword").ifEmpty { null }, c, dest = dest))
                }
                reply(ex, 200, JSONObject().put("index", i).put("address", address))
            }
            else -> reply(ex, 404, err("not found"))
        }
    }

    private fun cjSettingsJson() = coinjoin.settings().let { c ->
        // The bot token is never sent back, only whether it is set.
        JSONObject().put("notify_new_pools", coinjoin.notifyNewPools).put("auto_sign", coinjoin.autoSign)
            .put("telegram_set", c.optString("telegram_token").isNotEmpty()).put("telegram_chat", c.optString("telegram_chat"))
    }

    private fun eventJson(e: Coinjoin.Event) = JSONObject().put("at", e.at).put("title", e.title).put("text", e.text).put("pool", e.pool ?: "")

    private fun termsJson(t: Protocol.Terms) = JSONObject()
        .put("id", t.id).put("amount", t.amount).put("feeRate", t.feeRate).put("peers", t.peers)
        .put("minPeers", t.minPeers).put("maxPeers", t.maxPeers).put("expiresAt", t.expiresAt).put("private", t.private)
        .put("feeWithChange", CoinjoinTx.feeShare(t.feeRate, true, 1, t.script, t.outputs))
        .put("feeNoChange", CoinjoinTx.feeShare(t.feeRate, false, 1, t.script, t.outputs))
        .put("script", Protocol.scriptName(t.script)).put("maxInputs", t.maxInputs).put("version", t.version).put("outputs", t.outputs)
        .put("v5", t.v5).put("payments", JSONArray(t.payments)).put("mixTotal", t.mixTotal).put("test", Protocol.isTest(t))
        // Kilojoin v6: an asynchronous pool, and its windows (seconds).
        .put("v6", t.v6).also { o -> t.async?.let { o.put("async", it.toJson()) } }
        .put("joinable", walletFor(t.script) != null)

    private fun relaysJson() = JSONObject().put("relays", JSONArray(coinjoin.relays()))
        .put("defaults", JSONArray(com.kilombino.pyblockwatch.coinjoin.KjRelays.DEFAULTS)).put("max", com.kilombino.pyblockwatch.coinjoin.KjRelays.MAX_LIST)

    private fun coinjoinJson(w: NodeWallet): JSONObject {
        val o = JSONObject().put("enabled", coinjoin.enabled).put("relay", Protocol.RELAY).put("relays", relaysJson())
            .put("blocker", coinjoinBlocker() ?: JSONObject.NULL).put("settings", cjSettingsJson())
            .put("script", Protocol.scriptName(if (type() == ScriptType.P2TR) ScriptType.P2TR else ScriptType.P2WPKH))
            .put("taproot", walletFor(ScriptType.P2TR) != null).put("segwit", walletFor(ScriptType.P2WPKH) != null)
            .put("maxInputs", Protocol.MAX_INPUTS)
            .put("destinations", destinationsJson())
            .put("unlockedForAutoSign", secret != null)
            .put("waitingExact", JSONArray(coinjoin.waitingExact().map { JSONObject().put("value", it.value).put("create", it.create != null) }))
            .put("limits", JSONObject().put("minAmount", Protocol.MIN_AMOUNT).put("maxAmount", Protocol.MAX_AMOUNT)
                .put("testMinAmount", Protocol.TEST_MIN_AMOUNT).put("minPayment", Protocol.MIN_PAYMENT).put("maxOutputs", Protocol.MAX_OUTPUTS)
                .put("maxInputs", Protocol.MAX_INPUTS)
                .put("minPeers", Protocol.MIN_PEERS).put("maxPeers", Protocol.MAX_PEERS).put("voteMinutes", Protocol.VOTE_SECONDS / 60)
                .put("joinMinutes", PoolSession.JOIN_TIMEOUT / 60).put("dust", CoinjoinTx.DUST))
        o.put("mine", JSONArray(coinjoin.states().map { stateJson(it) }))
        if (coinjoin.enabled && coinjoinBlocker() == null) {
            val locked = coinjoin.lockedOutpoints(); val mixed = coinjoin.mixedScripts()
            val us = wallets().flatMap { x -> runCatching { x.utxos() }.getOrDefault(emptyList()) }.sortedByDescending { it.value }
            o.put("coins", JSONArray(us.map { u ->
                JSONObject().put("outpoint", u.outpoint).put("value", u.value).put("confirmations", u.confirmations)
                    .put("mixed", isMixed(hot, u, mixed)).put("change", u.branch == 1).put("inRound", u.outpoint in locked)
                    .put("address", walletOf(u).address(u.branch, u.index))
                    .put("type", if (u.type == ScriptType.P2TR) "p2tr" else "p2wpkh")
            }))
        }
        return o
    }

    private fun stateJson(st: PoolSession.State): JSONObject {
        // Off the session's lock: start() holds it while it waits on the relay (see PoolSession.planSnapshot).
        val plan = coinjoin.sessionOrNull(st.poolId)?.planSnapshot
        val people = if (st.round.isNotEmpty()) st.round.size else st.seats.size
        return JSONObject().put("id", st.poolId).put("amount", st.terms.amount).put("feeRate", st.terms.feeRate).put("outputs", st.terms.outputs)
            .put("creator", st.creator).put("private", st.terms.private).put("phase", st.phase.name).put("reason", st.reason).put("confs", st.confs)
            .put("people", people).put("minPeers", st.terms.minPeers).put("maxPeers", st.terms.maxPeers)
            .put("expiresAt", st.terms.expiresAt).put("phaseDeadline", st.phaseDeadline).put("voteDeadline", st.voteDeadline)
            .put("coinValue", st.seat.inputValue).put("coins", st.seat.coins.size).put("change", st.seat.changeValue)
            .put("script", Protocol.scriptName(st.terms.script))
            .put("dest", coinjoin.destOf(st.poolId)?.takeIf { it != Coinjoin.PAY }?.let { id ->
                coinjoin.destWhichOf(st.poolId) ?: destinations.list().firstOrNull { it.id == id }?.which() ?: "another wallet (removed since)" } ?: JSONObject.NULL)
            .put("v5", st.terms.v5).put("payments", JSONArray(st.terms.payments)).put("mixTotal", st.terms.mixTotal)
            // Kilojoin v6: the windows, whether the creator recorded our yes, our outputs acknowledged, and coins held after signing.
            .put("v6", st.terms.v6).also { o -> st.terms.async?.let { o.put("async", it.toJson()) } }
            .put("voteRecorded", st.voteAcked != null && st.voteAcked == st.voteId)
            .put("outputsAcked", st.handedIn.size).put("final", st.terms.async?.final ?: 0)
            .put("reserved", coinjoin.sessionOrNull(st.poolId)?.reserved == true)
            // Signed and over in time (called off, or the time to sign is over): held until freed by hand ([PoolSession.release]).
            .put("holdOver", coinjoin.sessionOrNull(st.poolId)?.holdOver == true).put("freed", st.freedAt > 0)
            // RELEASE MY COIN (1.8.0): from when, whether now, and "releasing N/6" once a spend of its coins is seen.
            .put("releasableFrom", st.releasableFrom).put("releasable", st.releasable(System.currentTimeMillis() / 1000))
            .put("releasing", st.releasing).put("conflictConfs", st.conflictConfs)
            // 1.8.1: a spend of its coin seen (the mempool is enough): the round leaves the page until it vanishes again.
            .put("spendSeen", st.spendSeen)
            .put("outpoints", JSONArray(st.seat.coins.map { it.outpoint }))
            .put("calledOff", st.calledOff).put("depth", PoolSession.DEPTH)
            .put("sending", st.terms.v6 && !st.postedSig && coinjoin.sessionOrNull(st.poolId)?.signed == true)
            // A payment through the pool: what it pays, and to whom (only on this server, never announced).
            .put("pay", coinjoin.isPay(st.poolId))
            .put("recipients", if (!coinjoin.isPay(st.poolId)) JSONArray() else JSONArray(st.mixScripts.mapIndexed { i, sp ->
                JSONObject().put("address", Spend.addressOf(sp)).put("amount", if (st.terms.v5 && st.creator) st.terms.payments.getOrElse(i) { 0L } else st.terms.amount) }))
            .put("iAsked", st.voteBy != null && st.voteBy == st.token?.let { Protocol.tokenHash(it) })
            .put("voted", st.votedOn != null && st.votedOn == st.voteId)
            .put("signed", st.postedSig).put("sigs", st.sigs.size).put("txid", st.txid ?: "")
            .put("planFee", plan?.fee ?: 0).put("planPeople", st.round.size).put("planCoins", plan?.coins?.size ?: 0)
            .put("planIdentical", plan?.outputs?.count { it.value == st.terms.amount } ?: 0)
            .put("planPayments", if (st.terms.v5) st.terms.payments.size else 0)
            // The transaction SIGN is pressed on: sent back with it, so a different one is never signed (1.8.6).
            .put("planTxid", plan?.let { CoinjoinTx.txid(it) } ?: "")
            // When it went out and ended, for HISTORY (as the app since 1.4.0).
            .put("sentAt", st.sentAt).put("endedAt", st.endedAt).put("created", st.created)
    }

    /** A user@domain handle isn't resolved on the server yet: only addresses. */
    private fun resolve(to: String): String {
        require(!to.contains("@")) { "Handles (user@domain) are not supported here yet: paste the address." }
        require(!to.trim().lowercase().startsWith("sp1")) { "Silent payments are not supported here yet." }
        return to.trim()
    }

    private fun ours(sl: Slot): Map<String, Pair<Int, Int>> {
        val m = HashMap<String, Pair<Int, Int>>()
        for (w in sl.wallets()) for (b in 0..1) for (i in 0 until OURS) m[w.script(b, i).toHex()] = b to i
        return m
    }

    /** The type of each of our scripts, for a replacement that spends coins of both accounts. */
    private fun oursTypes(sl: Slot): Map<String, ScriptType> {
        val m = HashMap<String, ScriptType>()
        for (w in sl.wallets()) for (b in 0..1) for (i in 0 until OURS) m[w.script(b, i).toHex()] = w.type
        return m
    }

    /** After a send went out: its change address is used, and a cancelled payment's perfect coins will never come. */
    /** RELEASE MY COIN: the new address each released round's coins go to (one per round). */
    private val releaseTo = ConcurrentHashMap<String, String>()

    private fun afterSent(sl: Slot, w: NodeWallet, d: Spend.Draft) {
        d.changeIndex?.let { (sl.walletFor(d.changeType) ?: w).freshChange() }
        if (d.cancels) runCatching { coinjoin.dropExact(d.cancelled) }
    }

    private fun review(ex: HttpExchange, sl: Slot, d: Spend.Draft) {
        val w = sl.wallet!!
        drafts[d.id] = d
        draftSlot[d.id] = sl.id
        val mix = mixWarning(sl, d)?.also { mixWarnings[d.id] = it }
        reply(ex, 200, JSONObject().put("draft", d.id).put("to", d.toAddress).put("amount", d.amount).put("fee", d.fee)
            .put("change", d.change).put("inputs", d.inputs.size).put("vbytes", d.vbytes)
            .put("changeAddress", d.changeIndex?.let { Spend.addressOf((sl.walletFor(d.changeType) ?: w).script(1, it)) } ?: JSONObject.NULL)
            .put("cancels", d.cancels)
            .put("recipients", JSONArray(d.recipients.map { (a, v) -> JSONObject().put("to", a).put("amount", v) }))
            .put("rate", d.fee / d.vbytes).put("concern", Spend.concern(d) ?: JSONObject.NULL)
            .put("replaces", d.replaces ?: JSONObject.NULL).put("replacedFee", d.replacedFee)
            .put("cpfpParent", d.cpfpParent ?: JSONObject.NULL).put("packageRate", d.packageRate)
            .put("mixWarning", mix ?: JSONObject.NULL))
    }

    // ------------------------------------------------------------------ setup

    /** Words can be made and checked only while there is no hot wallet yet. */
    private fun requireNoWallet() { require(!hasHot()) { "This server already has a hot wallet." } }

    /**
     * Adding wallet [id] (hot, watch-only or JAM). The first wallet on the server sets the password;
     * another one joins the same vault, so it needs the open session and that same password (as the
     * app asks the fingerprint to set up a second wallet). The vault's secret, or null for the first.
     */
    private fun beginAdd(ex: HttpExchange, b: JSONObject, id: String): Vault.Secret? {
        require(!has(id)) {
            when (id) {
                HOT -> "This server already has a hot wallet."
                WATCH -> "This server already watches a wallet: forget it first to watch another one."
                else -> "A JoinMarket wallet is already here: import again from its settings to replace it."
            }
        }
        if (!hasAny() || !vault.exists()) return null
        if (!authed(ex)) throw IllegalStateException("Unlock the wallet first.")
        return recheck(b)
    }

    private fun setupNew(ex: HttpExchange, b: JSONObject) {
        val existing = beginAdd(ex, b, HOT)
        // The words made from dice rolls (setup/dice), shown and written down before this; else random ones.
        val given = b.optString("words").trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val words = if (given.isNotEmpty()) given.also { require(Bip39.isValid(it)) { "These words are not a valid BIP-39 seed (a word is wrong or out of order)." } }
            else Bip39.fromEntropy(ByteArray(if (b.optInt("count", 12) == 24) 32 else 16).also { rnd.nextBytes(it) })
        finishHot(ex, words, b.optString("passphrase"), b.getString("password"), null, restored = false, existing = existing)
        // The new words are shown once, to be written down.
    }

    /**
     * Words from dice rolls, as the app's DiceScreen: 50 rolls for 12 words, 99 for 24, by SHA-256
     * (the same rolls give the same words on a SeedSigner). Nothing is stored: setup/new takes the
     * words once they are written down. [problems]: why the rolls don't look like real dice.
     */
    private fun setupDice(ex: HttpExchange, b: JSONObject) {
        requireNoWallet()
        val rolls = b.getString("rolls")
        reply(ex, 200, JSONObject().put("words", diceWords(rolls, b.optInt("count", 12)).joinToString(" "))
            .put("problems", JSONArray(com.kilombino.pyblockwatch.crypto.DiceCheck.problems(rolls))))
    }

    /** The master fingerprint of words + passphrase, to write down with them (the app's PassphraseFields). */
    private fun setupFingerprint(ex: HttpExchange, b: JSONObject) {
        requireNoWallet()
        val words = b.getString("words").trim().lowercase().split(Regex("\\s+"))
        require(Bip39.isValid(words)) { "These words are not a valid BIP-39 seed (a word is wrong or out of order)." }
        reply(ex, 200, JSONObject().put("fingerprint", fingerprintOf(words, b.optString("passphrase"))))
    }

    private fun setupRestore(ex: HttpExchange, b: JSONObject) {
        val existing = beginAdd(ex, b, HOT)
        val words = b.getString("words").trim().lowercase().split(Regex("\\s+"))
        require(Bip39.isValid(words)) { "These words are not a valid BIP-39 seed (a word is wrong or out of order)." }
        finishHot(ex, words, b.optString("passphrase"), b.getString("password"), b.optLong("since", 0).takeIf { it > 0 }, restored = true, existing = existing)
    }

    private fun finishHot(ex: HttpExchange, words: List<String>, passphrase: String, password: String, since: Long?, restored: Boolean,
                          existing: Vault.Secret? = null) {
        // Beside a watch-only or JAM wallet: the same password, and ROBLO's robots stay (their key is kept).
        val rk = existing?.robloKey ?: Vault.newRobloKey()
        vault.store(words, passphrase, password, rk)
        val s = Vault.Secret(words, passphrase, rk)
        roblo.unlocked(rk)
        val created = if (restored) null else runCatching { rpc.height() }.getOrNull()
        saveCfg {
            it.put("mode", "hot").put("type", "P2WPKH").put("accountKey", Spend.accountKey(s, ScriptType.P2WPKH)).put("view", HOT)
            // Where a new wallet's history starts: the Ark deposit needs no older scan.
            if (created != null) it.put("createdHeight", created) else it.remove("createdHeight")
        }
        secret = s
        ark.unlocked(s)
        saveCfg { it.put("accountKeyTr", Spend.accountKey(s, ScriptType.P2TR)) }
        openWallet(since, restored)
        if (existing == null) newSession(ex)
        reply(ex, 200, JSONObject().put("ok", true).apply { if (!restored) put("words", words.joinToString(" ")) })
    }

    /** The address type picked for a plain xpub ("p2wpkh", "p2tr", "p2sh-p2wpkh", "p2pkh"; or the older `taproot` flag). */
    private fun chosenType(b: JSONObject): ScriptType? = when (b.optString("type")) {
        "p2wpkh" -> ScriptType.P2WPKH; "p2tr" -> ScriptType.P2TR; "p2sh-p2wpkh" -> ScriptType.P2SH_P2WPKH; "p2pkh" -> ScriptType.P2PKH
        else -> if (b.optBoolean("taproot")) ScriptType.P2TR else null
    }

    private fun setupWatch(ex: HttpExchange, b: JSONObject) {
        val existing = beginAdd(ex, b, WATCH)
        val key = b.getString("key").trim().replace(Regex("\\s"), "")
        val parsed = runCatching { Bip32.parseExtendedPubKey(key) }.getOrElse { error(it.message ?: "Not an extended public key.") }
        // A ypub/zpub says its addresses; a plain xpub doesn't, so its type is asked (as the app since 1.2.4).
        val t = if (parsed.scriptType != ScriptType.P2PKH) parsed.scriptType
            else chosenType(b) ?: error("A plain xpub doesn't say which addresses it makes: pick the type your wallet uses.")
        if (existing == null) {
            val rk = Vault.newRobloKey()
            vault.store(listOf("watch-only"), "", b.getString("password"), rk)
            roblo.unlocked(rk)
        }
        saveCfg { it.put("watch", JSONObject().put("type", t.name).put("accountKey", key)).put("view", WATCH) }
        openWatch(b.optLong("since", 0).takeIf { it > 0 }, restored = true)
        if (existing == null) newSession(ex)
        reply(ex, 200, ok())
    }

    /**
     * 🫙 JAM: Jam's export (Settings › View in Kilowallet, `kilowallet-jm:v1:…`) as the third wallet.
     * [b] `since`: unix time to look back from (else from the oldest coin it holds).
     */
    private fun setupJam(ex: HttpExchange, b: JSONObject) {
        val existing = beginAdd(ex, b, JAM)
        val text = b.getString("export").trim()
        com.kilombino.pyblockwatch.data.JoinMarket.parse(text, NodeWallet.testnet)
        if (existing == null) {
            val rk = Vault.newRobloKey()
            vault.store(listOf("watch-only"), "", b.getString("password"), rk)
            roblo.unlocked(rk)
        }
        saveJam(text, b)
        if (existing == null) newSession(ex)
        reply(ex, 200, ok())
    }

    /** Import again from Jam (a new bond): the new export replaces the old one, in a node wallet of its own. */
    private fun jamImport(ex: HttpExchange, b: JSONObject) {
        require(hasJam()) { "Import the JoinMarket wallet first." }
        val text = b.getString("export").trim()
        val e = com.kilombino.pyblockwatch.data.JoinMarket.parse(text, NodeWallet.testnet)
        val old = jam
        if (old != null && old.export.encode() != e.encode()) old.unload()
        saveJam(text, b)
        reply(ex, 200, jamJson())
    }

    private fun saveJam(text: String, b: JSONObject) {
        val since = b.optLong("since", 0).takeIf { it > 0 } ?: jamCfg()?.takeIf { it.has("since") && !it.isNull("since") }?.getLong("since")
        saveCfg { it.put("jam", JSONObject().put("export", text).put("since", since ?: JSONObject.NULL)).put("view", JAM) }
        openJam()
    }

    /**
     * Forget one wallet (as the app's FORGET in each wallet's settings). The others stay, and so do
     * the password and ROBLO's robots; forgetting the last one empties the server as before 0.13.0.
     */
    private fun forget(ex: HttpExchange, b: JSONObject, which: String) {
        require(has(which)) { "There is no such wallet here." }
        val s = recheck(b)
        when (which) {
            HOT -> {
                require(coinjoin.live().isEmpty()) { "A coin of this wallet is in a coinjoin round: leave the pool first." }
                require(!joinblaket.running) { JoinBlaket.BUSY }
                require(RobloWallet.request.value == null) { "Roblosats is waiting for this wallet (a payment or an address): answer it first." }
                coinjoin.clear()
                // The Ark wallet goes too, but its folder is only set aside: it may still hold coins.
                ark.forget()
                saveCfg { for (k in listOf("accountKey", "accountKeyTr", "mode", "type", "createdHeight", "keyOrigin")) it.remove(k) }
                hot.wallet = null; hot.walletTr = null; secret = null
            }
            WATCH -> {
                require(RobloWallet.request.value == null) { "Roblosats is waiting for this wallet (a payment or an address): answer it first." }
                saveCfg { it.remove("watch") }
                watch.wallet = null
            }
            JAM -> {
                jam?.unload()
                saveCfg { it.remove("jam") }
                jam = null; jamError = null
                File(dir, "jam/jam-state.json").delete()
            }
        }
        if (!hasAny()) {
            // The last one: as before 0.13.0, the vault and Roblosats' robots (their key was in it) go too.
            roblo.forget()
            File(dir, "vault.json").delete()
            saveCfg { it.remove("view") }
            secret = null; token = null
        } else {
            // The words leave the vault; the password and ROBLO's key stay.
            if (which == HOT) vault.store(listOf("watch-only"), "", b.getString("password"), s.robloKey)
            saveCfg { it.put("view", listOf(HOT, WATCH, JAM).first { id -> has(id) }) }
        }
        reply(ex, 200, ok())
    }

    private fun unlock(ex: HttpExchange, b: JSONObject) {
        val s = try { vault.open(b.getString("password")) } catch (e: Vault.WrongPassword) {
            Thread.sleep(1500) // slows guessing down
            return reply(ex, 403, err("Wrong password."))
        }
        secret = if (hasHot()) s else null
        // ROBLO's store key: in the vault since 0.12.0; a vault from before gets one now (same password).
        val rk = s.robloKey ?: Vault.newRobloKey().also { k -> vault.store(s.words, s.passphrase, b.getString("password"), k) }
        roblo.unlocked(rk)
        // Ark runs with the words: it starts (or goes on) once unlocked, and keeps running after a lock.
        if (hasHot()) { ark.unlocked(s); runCatching { ensureTaproot(s) } }
        newSession(ex)
        reply(ex, 200, ok())
    }

    // ------------------------------------------------------------------ 🫙 JAM

    /** Bond alerts every 15 minutes (the app's JamWatch.alerts): StartOS notifications, Telegram, the page. */
    private fun jamAlerts() {
        val j = jam ?: return
        if (!chain.ok || jamImporting || j.scanning()) return
        val v = j.view()
        j.alerts(v.bondStates, System.currentTimeMillis() / 1000) { t, x -> coinjoin.emit(t, x, null) }
    }

    private fun jamJson(): JSONObject {
        val c = jamCfg() ?: return JSONObject().put("imported", false)
        val o = JSONObject().put("imported", true).put("since", c.opt("since") ?: JSONObject.NULL)
        market?.let { m -> o.put("price", JSONObject().put("usd", m.optDouble("xbtUsd")).put("eur", m.optDouble("xbtEur"))
            .put("perUsd", m.optJSONObject("fiatPerUsd") ?: JSONObject())) }
        o.put("settings", settingsJson(hot))
        jamError?.let { return o.put("error", it) }
        val j = jam ?: return o.put("importing", true)
        o.put("node", j.name).put("network", j.export.network).put("fingerprint", j.export.fingerprint ?: JSONObject.NULL)
            .put("coinType", j.export.coinType)
        if (jamImporting || j.scanning()) return o.put("importing", true)
        val v = runCatching { j.view() }.getOrElse { return o.put("error", it.message ?: "node error") }
        val now = System.currentTimeMillis() / 1000
        runCatching { j.alerts(v.bondStates, now) { t, x -> coinjoin.emit(t, x, null) } }
        fun coin(c: com.kilombino.pyblockwatch.data.JamLedger.Coin) = JSONObject().put("txid", c.txid).put("vout", c.vout).put("value", c.value)
            .put("address", c.address).put("path", c.path).put("jar", c.jar ?: JSONObject.NULL).put("chainIndex", c.chainIndex)
            .put("confirmations", c.confirmations).put("pending", c.pending).put("bond", c.bond).put("coinbase", c.coinbase)
        val jars = JSONArray()
        for (jar in 0..4) {
            val cs = v.coins.filter { it.jar == jar && !it.bond }
            jars.put(JSONObject().put("jar", jar).put("name", com.kilombino.pyblockwatch.data.JoinMarket.JARS[jar]).put("total", cs.sumOf { it.value })
                .put("coins", JSONArray(cs.map { coin(it) })))
        }
        val states = v.bondStates.associateBy { it.bond.timenumber }
        val bonds = JSONArray(j.bonds.map { s ->
            val st = states[s.bond.timenumber]
            val coinOf = st?.txid?.let { id -> v.coins.firstOrNull { "${it.txid}:${it.vout}" == id } }
            JSONObject().put("timenumber", s.bond.timenumber).put("locktime", s.bond.locktime)
                .put("date", com.kilombino.pyblockwatch.data.JoinMarket.date(s.bond.locktime))
                .put("address", s.address).put("path", s.path)
                .put("status", st?.status(now)?.name ?: JSONObject.NULL)
                .put("value", st?.value ?: JSONObject.NULL).put("extraValue", st?.extraValue ?: 0)
                .put("coin", st?.txid ?: JSONObject.NULL).put("confirmations", coinOf?.confirmations ?: 0)
                .put("confirmationTime", st?.confirmationTime ?: JSONObject.NULL)
                .put("zeroAt", st?.zeroAt ?: JSONObject.NULL).put("currentValue", st?.currentValue(now) ?: JSONObject.NULL)
                .put("days", ((s.bond.locktime - now + 86_399) / 86_400))
                .put("alert", st?.let { com.kilombino.pyblockwatch.data.JoinMarket.alertFor(it, now)?.name } ?: JSONObject.NULL)
        })
        val e = v.earnings
        o.put("height", v.height).put("total", v.total).put("unconfirmed", v.unconfirmed).put("bondTotal", v.bondTotal)
            .put("jars", jars).put("bonds", bonds)
            .put("bondCoins", JSONArray(v.coins.filter { it.bond }.map { coin(it) }))
            .put("earnings", JSONObject().put("total", e.total).put("count", e.count).put("joins", JSONArray(e.joins.map { m ->
                JSONObject().put("txid", m.txid).put("earned", m.earned).put("jar", m.jar ?: JSONObject.NULL).put("amount", m.amount)
                    .put("equalOutputs", m.equalOutputs).put("confirmations", m.confirmations).put("pending", m.pending)
            })).put("perJar", JSONArray((0..4).map { e.forJar(it).let { f -> JSONObject().put("total", f.total).put("count", f.count) } })))
            .put("transactions", JSONArray(v.moves.map { m ->
                JSONObject().put("txid", m.txid).put("confirmations", m.confirmations).put("time", m.time).put("net", m.net)
                    .put("jars", JSONObject().also { jo -> m.jars.forEach { (k, n) -> jo.put(k.toString(), n) } })
                    .put("fee", m.fee?.takeIf { f -> m.net < 0 && f <= -m.net } ?: JSONObject.NULL)
            }))
            .put("unlockWarningDays", com.kilombino.pyblockwatch.data.JoinMarket.UNLOCK_WARNING_S / 86_400)
        // The tabs of 1.8.0 (ACTIVITY · COINS · MINED · ADDRESSES, per jar or all): every coin, every address looked at,
        // and the mined rewards still maturing (each with its jar), as the hot wallet's.
        o.put("coins", JSONArray(v.coins.map { coin(it) }))
        o.put("addresses", JSONArray(v.rows.map { r ->
            JSONObject().put("address", r.address).put("path", r.path).put("jar", r.jar ?: JSONObject.NULL).put("chainIndex", r.chainIndex)
                .put("index", r.index).put("used", r.isUsed).put("total", r.total)
        }))
        if (v.maturing.isNotEmpty()) runCatching {
            val tipHash = rpc.call("getbestblockhash") as String
            val m = Maturity.json(v.maturing.sumOf { it.coin.value }, v.maturing.map { it.coin }, v.height, Maturity.pace(rpc, tipHash, v.height))
            val by = v.maturing.associateBy { it.coin.txid to it.coin.vout }
            val cs = m.getJSONArray("coins")
            for (k in 0 until cs.length()) cs.getJSONObject(k).let { c -> by[c.getString("txid") to c.getInt("vout")]?.let { x ->
                c.put("address", x.address).put("path", x.path).put("jar", x.jar ?: JSONObject.NULL) } }
            o.put("maturing", m)
        }
        return o
    }

    // ------------------------------------------------------------------ JSON

    private fun keyOrigin(sl: Slot): String = if (sl.isHot) cfg().optString("keyOrigin") else watchCfg()?.optString("keyOrigin").orEmpty()
    private fun saveKeyOrigin(sl: Slot, origin: String) = saveCfg { c ->
        if (sl.isHot) c.put("keyOrigin", origin) else c.optJSONObject("watch")?.put("keyOrigin", origin)
    }

    private fun settingsJson(sl: Slot) = cfg().let { c ->
        JSONObject().put("streetDefault", c.optBoolean("streetDefault", true)).put("prices", c.optBoolean("prices", true))
            .put("explorer", c.optString("explorer", "https://mempool.kilombino.com")).put("keyOrigin", keyOrigin(sl))
    }

    private fun walletJson(sl: Slot, w: NodeWallet): JSONObject {
        val o = JSONObject().put("mode", sl.id).put("type", (if (sl.isHot) type() else watchType()).name).put("node", w.name)
        sl.error?.let { return o.put("error", it) }
        if (sl.importing) return o.put("importing", true)
        val bals = runCatching { sl.wallets().map { it to it.balance() } }.getOrElse { return o.put("error", it.message ?: "node error") }
        val conf = bals.sumOf { it.second.confirmed }; val pending = bals.sumOf { it.second.pending }
        // Mined rewards still maturing: not in the balance, never spendable, shown apart.
        val immature = bals.sumOf { it.second.immature }
        val maturing = if (immature <= 0) null else runCatching {
            val tipHash = rpc.call("getbestblockhash") as String
            val tip = (rpc.call("getblockheader", tipHash) as JSONObject).getInt("height")
            val coins = bals.filter { it.second.immature > 0 }.flatMap { it.first.maturing(tipHash, tip) }
            Maturity.json(immature, coins, tip, Maturity.pace(rpc, tipHash, tip))
        }.getOrElse { JSONObject().put("total", immature).put("coins", JSONArray()).put("estimate", true) }
        // One movement per transaction: one that touches both accounts adds up what it did to each.
        val txs = sl.wallets().flatMap { x -> runCatching { x.transactions() }.getOrDefault(emptyList()) }
            .groupBy { it.txid }.values.map { g ->
                NodeWallet.Tx(g[0].txid, g.sumOf { it.net }, g.maxOf { it.confirmations }, g.maxOf { it.time }, g.mapNotNull { it.fee }.maxOrNull())
            }.sortedWith(compareBy({ it.confirmations > 0 }, { if (it.confirmations > 0) it.confirmations.toLong() else -it.time }))
        // Mined rewards still maturing are among the movements: what was left after each counts them.
        var left = conf + pending + immature
        val txArr = JSONArray()
        for (t in txs) {
            // A send's miners' fee, when it makes sense (Knots reports one even for a round with
            // other people's inputs, where it is not ours): the page shows the recipient's amount
            // and the fee apart (Kilowallet 1.6.6).
            val fee = t.fee?.takeIf { f -> t.net < 0 && f >= 0 && f <= -t.net }
            txArr.put(JSONObject().put("txid", t.txid).put("net", t.net).put("confirmations", t.confirmations)
                .put("time", t.time).put("left", left).put("fee", fee ?: JSONObject.NULL))
            left -= t.net
        }
        val utxos = sl.wallets().flatMap { it.utxos() }.sortedByDescending { it.value }
        val (ri, ra) = w.receive()
        val locked = coinjoin.lockedOutpoints(); val mixed = coinjoin.mixedScripts()
        // Coins a signed Kilojoin round holds past its time: listed apart in coin control (1.8.0).
        val held = if (sl.isHot) coinjoin.heldOutpoints() else emptyMap()
        o.put("confirmed", conf).put("pending", pending).put("immature", immature).put("transactions", txArr)
            .apply { maturing?.let { put("maturing", it) } }
            .put("coins", JSONArray(utxos.map { u ->
                JSONObject().put("outpoint", u.outpoint).put("value", u.value).put("confirmations", u.confirmations)
                    .put("address", sl.walletOf(u).address(u.branch, u.index)).put("change", u.branch == 1)
                    .put("type", if (u.type == ScriptType.P2TR) "p2tr" else "p2wpkh")
                    // Its derivation path, as the app lists addresses ("m/84'/0'/0'/0/3").
                    .put("path", "m/${purposeOf(sl.walletOf(u).type)}'/0'/0'/${u.branch}/${u.index}")
                    .put("mixed", isMixed(sl, u, mixed)).put("inRound", u.outpoint in locked && u.outpoint !in held)
                    .also { c -> held[u.outpoint]?.let { x -> c.put("held", JSONObject().put("pool", x.poolId).put("from", x.releasableFrom).put("pay", x.pay)) } }
            }))
            .put("receive", JSONObject().put("index", ri).put("address", ra).put("path", "${ri}"))
            .put("taproot", sl.walletTr != null)
            .apply { sl.walletTr?.receive()?.let { (ti, ta) -> put("receiveTr", JSONObject().put("index", ti).put("address", ta)) } }
            .put("height", runCatching { rpc.height() }.getOrDefault(0))
            // A pruned node: coins older than its blocks (found in its UTXO set), and whether that look is still going.
            .put("pruned", NodeWallet.pruneHeight(rpc) ?: JSONObject.NULL)
            .put("older", JSONObject().put("count", sl.wallets().sumOf { x -> runCatching { x.olderCoins().size }.getOrDefault(0) })
                .put("pending", sl.wallets().any { it.olderPending }))
            .put("accountKey", if (sl.isHot) cfg().optString("accountKey") else watchCfg()?.optString("accountKey").orEmpty())
            .put("settings", settingsJson(sl))
            .put("contacts", cfg().optJSONArray("contacts") ?: JSONArray())
        market?.let { m -> o.put("price", JSONObject().put("usd", m.optDouble("xbtUsd")).put("eur", m.optDouble("xbtEur"))
            .put("perUsd", m.optJSONObject("fiatPerUsd") ?: JSONObject())) }
        return o
    }

    private fun purposeOf(t: ScriptType) = when (t) { ScriptType.P2PKH -> 44; ScriptType.P2SH_P2WPKH -> 49; ScriptType.P2WPKH -> 84; ScriptType.P2TR -> 86 }

    private fun destinationsJson(): JSONArray = JSONArray(destinations.list().map { d ->
        d.public().put("scanning", destinations.scanning(d))
    })

    companion object {
        const val VERSION = "0.13.0"
        /** The three wallets of the switch at the top, as the app's: 🔥 HOT, 👁 WATCH, 🫙 JAM. */
        const val HOT = "hot"
        const val WATCH = "watch"
        const val JAM = "jam"
        /** How far (per branch) a replaced transaction's coins are looked up in this wallet. */
        const val OURS = 400

        /** 12 words from exactly 50 rolls (1–6), 24 from 99: SHA-256 of the rolls, as SeedSigner and the app. */
        fun diceWords(rolls: String, count: Int): List<String> {
            val needed = if (count == 24) 99 else 50
            require(rolls.length == needed && rolls.all { it in '1'..'6' }) { "$needed rolls of 1 to 6 are needed for $count words." }
            return Bip39.fromEntropy(Bip39.entropyFromDiceRolls(rolls, if (count == 24) 256 else 128))
        }

        /** The master key's fingerprint of [words] with [passphrase], in hex (what Sparrow and SeedSigner show). */
        fun fingerprintOf(words: List<String>, passphrase: String): String =
            com.kilombino.pyblockwatch.crypto.Bip32Priv.fromSeed(Bip39.toSeed(words, passphrase)).fingerprint().toHex()
    }
}
