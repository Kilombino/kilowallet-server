package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.crypto.Address
import com.kilombino.pyblockwatch.crypto.Base58
import com.kilombino.pyblockwatch.crypto.Bip32
import com.kilombino.pyblockwatch.crypto.Hashes
import com.kilombino.pyblockwatch.crypto.Hashes.toHex
import com.kilombino.pyblockwatch.crypto.ScriptType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The wallet as the node sees it: a watch-only descriptor wallet in the node (no private keys,
 * only the account key), which tracks history, the mempool and balances for us, pruned node
 * included. The keys never enter the node; signing happens in [Spend].
 *
 * Addresses are derived here from the account key (the same code as the app) and handed out
 * from a persisted counter, never reused.
 */
class NodeWallet(private val dir: File, private val rpc: Rpc, accountKey: String, val type: ScriptType) {
    private val account = Bip32.parseExtendedPubKey(accountKey)
    /** The key as the node's descriptors want it: "xpub" version bytes on mainnet. */
    // The node's descriptors want an xpub on mainnet and a tpub on regtest/testnet (tests only).
    private val descKey = toVersion(accountKey, if (testnet) 0x043587CF else 0x0488B21E)
    /** The name before 0.8.0: one node wallet per account key only. */
    private val legacyName = "kilowallet-" + Hashes.sha256(descKey.toByteArray()).toHex().take(10)
    private val namesFile = File(dir, "node-wallets.json")
    /**
     * One node wallet per account key AND address type (as the app since 1.2.4): the descriptors
     * are imported only when the node wallet is made, so the same key read as bc1q and then as
     * Taproot would keep the bc1q descriptors and every bc1p address would look unused. Native
     * SegWit keeps its old name; another type keeps the old name too when the node wallet of
     * that name already holds this type's descriptors (made by an earlier version), see [ensure].
     */
    @Volatile var name: String = if (type == ScriptType.P2WPKH) legacyName else (chosenName() ?: typedName())
        private set
    private fun typedName() = "kilowallet-" + Hashes.sha256((descKey + ":" + type.name).toByteArray()).toHex().take(10)
    private fun chosenName(): String? = runCatching { JSONObject(namesFile.readText()).optString(typedName()).ifEmpty { null } }.getOrNull()
    @Synchronized private fun choose(n: String) {
        val o = runCatching { JSONObject(namesFile.readText()) }.getOrDefault(JSONObject())
        o.put(typedName(), n); namesFile.writeText(o.toString()); name = n
    }
    private val stateFile = File(dir, "addresses.json")

    data class Tx(val txid: String, val net: Long, val confirmations: Int, val time: Long, val fee: Long?)
    data class Utxo(val txid: String, val vout: Int, val value: Long, val confirmations: Int, val branch: Int, val index: Int,
                    /** The account it belongs to: the wallet's own type, or Taproot for a hot wallet's second account. */
                    val type: ScriptType = ScriptType.P2WPKH) {
        val outpoint get() = "$txid:$vout"
    }

    // ------------------------------------------------------------------ addresses

    private fun state(): JSONObject = if (stateFile.exists()) JSONObject(stateFile.readText()) else JSONObject()
    private fun saveState(o: JSONObject) { stateFile.writeText(o.toString()) }
    private fun top(branch: Int): Int = state().optJSONObject(name)?.optInt("top$branch", 0) ?: 0
    @Synchronized private fun bump(branch: Int, to: Int) {
        val o = state(); val w = o.optJSONObject(name) ?: JSONObject().also { o.put(name, it) }
        if (to > w.optInt("top$branch", 0)) { w.put("top$branch", to); saveState(o) }
    }

    /** The receive and change branch keys, derived once; each address is then one step from them, and kept. */
    private val branches = arrayOf(Bip32.deriveChild(account, 0), Bip32.deriveChild(account, 1))
    private val pubkeys = java.util.concurrent.ConcurrentHashMap<Long, ByteArray>()
    fun pubkey(branch: Int, index: Int): ByteArray =
        pubkeys.getOrPut((branch.toLong() shl 32) or index.toLong()) { Bip32.deriveChild(branches[branch], index).pubkey() }
    fun address(branch: Int, index: Int): String =
        if (type == ScriptType.P2TR) Spend.addressOf(script(branch, index)) else Address.encode(pubkey(branch, index), type)
    private val scriptsMemo = java.util.concurrent.ConcurrentHashMap<Long, ByteArray>()
    /** Kept too: a Taproot script costs another point multiplication (the tweak). */
    fun script(branch: Int, index: Int): ByteArray =
        scriptsMemo.getOrPut((branch.toLong() shl 32) or index.toLong()) { Address.scriptPubKey(pubkey(branch, index), type) }

    /** The next unused receive address (the same one until something arrives on it, or [next]). */
    fun receive(): Pair<Int, String> { val i = top(0); return i to address(0, i) }
    fun next(): Pair<Int, String> { bump(0, top(0) + 1); return receive() }
    /** A fresh change script, reserved so the next send does not reuse it. */
    @Synchronized fun freshChange(): Pair<Int, ByteArray> { val i = top(1); bump(1, i + 1); return i to script(1, i) }
    fun peekChange(): Pair<Int, ByteArray> { val i = top(1); return i to script(1, i) }
    /**
     * A fresh receive script nobody has been shown (a coinjoin's mixed output, an exact coin):
     * the address on screen may already be with someone, so it is skipped, and the page moves
     * on to the next one.
     */
    @Synchronized fun reserveReceive(): Pair<Int, ByteArray> { val i = top(0) + 1; bump(0, i + 1); return i to script(0, i) }

    /** branch/index of each script we hand out or watch, for matching node results back. */
    private fun scripts(): Map<String, Pair<Int, Int>> {
        val m = HashMap<String, Pair<Int, Int>>()
        for (b in 0..1) for (i in 0 until top(b) + GAP) m[script(b, i).toHex()] = b to i
        return m
    }

    // ------------------------------------------------------------------ the node's wallet

    private fun desc(branch: Int): String = when (type) {
        ScriptType.P2WPKH -> "wpkh($descKey/$branch/*)"
        ScriptType.P2SH_P2WPKH -> "sh(wpkh($descKey/$branch/*))"
        ScriptType.P2PKH -> "pkh($descKey/$branch/*)"
        ScriptType.P2TR -> "tr($descKey/$branch/*)"
    }

    private fun withChecksum(d: String): String = (rpc.call("getdescriptorinfo", d) as JSONObject).getString("descriptor")

    /**
     * Make sure the node has this wallet loaded, creating and importing it the first time.
     * [rescanFrom]: a unix time to look back from (a restored wallet), or null for "now".
     */
    /**
     * Where a restored wallet's history starts, found without a full rescan: the oldest coin it
     * still holds (scantxoutset), less a margin, but never before what a pruned node keeps.
     * Null when it holds nothing (then there is nothing to look back for).
     */
    fun autoSince(): Long? {
        val desc = JSONArray()
        for (b in 0..1) desc.put(JSONObject().put("desc", desc(b)).put("range", RANGE))
        val r = rpc.call("scantxoutset", "start", desc, timeoutMs = 1_800_000) as JSONObject
        val u = r.getJSONArray("unspents")
        val minH = (0 until u.length()).map { u.getJSONObject(it).getInt("height") }.filter { it > 0 }.minOrNull() ?: return null
        val info = rpc.call("getblockchaininfo") as JSONObject
        val from = maxOf(minH - 6, if (info.optBoolean("pruned")) info.optInt("pruneheight") else 0)
        val hash = rpc.call("getblockhash", from) as String
        return clampSince(rpc, (rpc.call("getblockheader", hash) as JSONObject).getLong("time") - 7200)
    }

    /**
     * Not native SegWit, first time here: an earlier version may have made this wallet under the
     * key-only name. Kept if that node wallet watches this very type; otherwise the typed name.
     */
    val nameResolved: Boolean get() = type == ScriptType.P2WPKH || chosenName() != null

    fun resolveName() {
        if (nameResolved) return
        val loaded = (rpc.call("listwallets") as JSONArray).toList().map { it.toString() }
        val wasLoaded = legacyName in loaded
        val there = wasLoaded || runCatching { rpc.call("loadwallet", legacyName) }.isSuccess
        val mine = there && runCatching {
            val d = (rpc.call("listdescriptors", wallet = legacyName) as JSONObject).getJSONArray("descriptors")
            val want = desc(0).substringBefore('(') + "("
            (0 until d.length()).any { d.getJSONObject(it).getString("desc").startsWith(want) }
        }.getOrDefault(false)
        if (there && !mine && !wasLoaded) runCatching { rpc.call("unloadwallet", legacyName) }
        choose(if (mine) legacyName else typedName())
    }

    fun ensure(rescanFrom: Long? = null) {
        resolveName()
        val loaded = (rpc.call("listwallets") as JSONArray).toList().map { it.toString() }
        if (name in loaded) return
        val exists = runCatching { rpc.call("loadwallet", name) }.isSuccess
        if (exists) return
        rpc.call("createwallet", name, true, true, "", false, true, true) // no keys, blank, descriptors, load on startup
        val req = JSONArray()
        val from = rescanFrom?.let { clampSince(rpc, it) }
        for (b in 0..1) req.put(JSONObject().put("desc", withChecksum(desc(b))).put("range", JSONArray().put(0).put(RANGE))
            .put("timestamp", from ?: "now").put("internal", b == 1).put("active", false))
        rpc.call("importdescriptors", req, timeoutMs = 3_600_000, wallet = name)
    }

    /** Look back again for older history (a restored wallet on an unpruned node). Slow. */
    fun rescan(fromHeight: Int) { rpc.call("rescanblockchain", maxOf(fromHeight, pruneHeight(rpc) ?: 0), timeoutMs = 6 * 3_600_000, wallet = name) }

    /**
     * What the node's wallet holds: [confirmed] and [pending] can be spent (and are the balance);
     * [immature] is mined rewards still maturing, never spendable until the node says so.
     */
    data class Balance(val confirmed: Long, val pending: Long, val immature: Long)

    fun balance(): Balance {
        val m = (rpc.call("getbalances", wallet = name) as JSONObject).let { it.optJSONObject("mine") ?: it.getJSONObject("watchonly") }
        return Balance(sats(m.getDouble("trusted")) + olderCoins().sumOf { it.value }, sats(m.getDouble("untrusted_pending")), sats(m.optDouble("immature", 0.0)))
    }

    // ------------------------------------------------------------------ a pruned node: coins older than its blocks

    private val olderFile = File(dir, "older-coins.json")
    @Volatile private var olderScanning = false

    /**
     * A pruned node has no blocks below its prune height, so a wallet restored or watched on it (its
     * rescan can't start any earlier) never learns of coins it received before that. They are still
     * in the node's UTXO set: one scantxoutset of this wallet's descriptors finds them (in the
     * background, once per wallet; [rescanOlder] again), kept in older-coins.json with what signing
     * needs (value, branch, index), and each is checked with gettxout every time, so a spent one goes.
     * Their movements can't be listed (the blocks are gone); they count in the balance and can be
     * spent like any other coin. Nothing on an unpruned node.
     */
    fun olderCoins(): List<Utxo> {
        if (pruneHeight(rpc) == null) return emptyList()
        if (!olderFile.exists()) { startOlderScan(); return emptyList() }
        val o = runCatching { JSONObject(olderFile.readText()).optJSONObject(name) }.getOrNull() ?: run { startOlderScan(); return emptyList() }
        val known = runCatching { (rpc.call("listunspent", 0, 9_999_999, JSONArray(), true, wallet = name) as JSONArray)
            .let { a -> (0 until a.length()).map { a.getJSONObject(it).let { u -> u.getString("txid") + ":" + u.getInt("vout") } }.toSet() } }.getOrDefault(emptySet())
        val a = o.optJSONArray("coins") ?: return emptyList()
        return (0 until a.length()).mapNotNull { k ->
            val c = a.getJSONObject(k)
            val op = c.getString("txid") + ":" + c.getInt("vout")
            OLDER[op] = c.getLong("value") to script(c.getInt("branch"), c.getInt("index"))
            if (op in known) return@mapNotNull null // the node's wallet sees it after all
            val out = runCatching { rpc.txOut(c.getString("txid"), c.getInt("vout")) }.getOrNull() ?: return@mapNotNull null
            Utxo(c.getString("txid"), c.getInt("vout"), c.getLong("value"), out.optInt("confirmations"), c.getInt("branch"), c.getInt("index"), type)
        }
    }

    /** Whether the one-time look for older coins is still going. */
    val olderPending: Boolean get() = olderScanning

    fun rescanOlder() { synchronized(this) { if (olderFile.exists()) runCatching { val o = JSONObject(olderFile.readText()); o.remove(name); olderFile.writeText(o.toString()) } }; startOlderScan() }

    @Synchronized private fun startOlderScan() {
        if (olderScanning) return
        olderScanning = true
        Thread {
            try {
                val desc = JSONArray()
                for (b in 0..1) desc.put(JSONObject().put("desc", desc(b)).put("range", RANGE))
                var r: JSONObject? = null
                // One scan at a time on the node: another one (another wallet's) going means wait.
                for (i in 0 until 60) {
                    r = runCatching { rpc.call("scantxoutset", "start", desc, timeoutMs = 3_600_000) as JSONObject }.getOrNull()
                    if (r != null) break
                    Thread.sleep(20_000)
                }
                val u = r?.getJSONArray("unspents") ?: return@Thread
                val by = HashMap<String, Pair<Int, Int>>()
                for (b in 0..1) for (i in 0..RANGE) by[script(b, i).toHex()] = b to i
                val coins = JSONArray()
                for (k in 0 until u.length()) {
                    val x = u.getJSONObject(k)
                    val (b, i) = by[x.getString("scriptPubKey")] ?: continue
                    coins.put(JSONObject().put("txid", x.getString("txid")).put("vout", x.getInt("vout")).put("value", sats(x.getDouble("amount")))
                        .put("height", x.optInt("height")).put("branch", b).put("index", i))
                    bump(b, i + 1)
                }
                synchronized(this) {
                    val o = runCatching { JSONObject(olderFile.readText()) }.getOrDefault(JSONObject())
                    o.put(name, JSONObject().put("coins", coins).put("at", r.optInt("height")))
                    val tmp = File(dir, "older-coins.json.tmp"); tmp.writeText(o.toString()); tmp.renameTo(olderFile)
                }
                System.err.println("[$name] pruned node: ${coins.length()} coin(s) found in the UTXO set")
            } catch (e: Exception) {
                System.err.println("[$name] pruned node: the look for older coins failed: ${e.message}")
            } finally { olderScanning = false }
        }.apply { isDaemon = true }.start()
    }

    /** A previous output (a coin this wallet spent): from its transaction, or, a pruned node's older coin, from what the scan kept. */
    fun prevOut(txid: String, vout: Int): com.kilombino.pyblockwatch.crypto.TxParse.Out =
        runCatching { com.kilombino.pyblockwatch.crypto.TxParse.parse(rawTx(txid)).outputs[vout] }.getOrElse { e ->
            OLDER["$txid:$vout"]?.let { (v, sp) -> com.kilombino.pyblockwatch.crypto.TxParse.Out(v, sp) } ?: throw e
        }

    @Volatile private var maturingCache: Pair<String, List<Maturity.Coin>>? = null

    /**
     * The wallet's mined rewards still maturing, as the node's wallet lists them (category
     * "immature"): only the blocks young enough to hold one are looked through, once per tip.
     */
    fun maturing(tipHash: String, tip: Int): List<Maturity.Coin> {
        maturingCache?.let { (h, l) -> if (h == tipHash) return l }
        val from = tip - Maturity.LONG_MATURITY
        val since = if (from <= 0) "" else rpc.call("getblockhash", from) as String
        val r = (rpc.call("listsinceblock", since, 1, true, wallet = name) as JSONObject).getJSONArray("transactions")
        val l = (0 until r.length()).map { r.getJSONObject(it) }.filter { it.optString("category") == "immature" }
            .map { Maturity.Coin(it.getString("txid"), it.optInt("vout"), sats(it.getDouble("amount")), it.optInt("blockheight")) }
            .distinctBy { it.txid to it.vout }
        maturingCache = tipHash to l
        return l
    }

    fun utxos(): List<Utxo> = (walletUtxos() + olderCoins()).sortedByDescending { it.value }

    private fun walletUtxos(): List<Utxo> {
        val by = scripts()
        val r = rpc.call("listunspent", 0, 9_999_999, JSONArray(), true, wallet = name) as JSONArray
        return (0 until r.length()).mapNotNull { k ->
            val o = r.getJSONObject(k)
            val (b, i) = by[o.getString("scriptPubKey")] ?: return@mapNotNull null
            bump(b, i + 1)
            Utxo(o.getString("txid"), o.getInt("vout"), sats(o.getDouble("amount")), o.getInt("confirmations"), b, i, type)
        }.sortedByDescending { it.value }
    }

    private val txCache = java.util.concurrent.ConcurrentHashMap<String, Tx>()
    private val sentFile = File(dir, "sent.json")

    /** Transactions this server broadcast: a payment to ourselves only (a CPFP, a consolidation)
     *  never shows in listtransactions, which leaves change out. */
    @Synchronized fun noteSent(txid: String) {
        val a = if (sentFile.exists()) JSONArray(sentFile.readText()) else JSONArray()
        a.put(txid); sentFile.writeText(a.toString())
    }
    private fun sent(): List<String> = if (sentFile.exists()) JSONArray(sentFile.readText()).let { a -> (0 until a.length()).map { a.getString(it) } } else emptyList()

    /** Movements, newest first: what each transaction did to the wallet (a send includes its fee). */
    fun transactions(count: Int = 500): List<Tx> {
        val r = rpc.call("listtransactions", "*", count, 0, true, wallet = name) as JSONArray
        val by = scripts().entries.associate { (_, bi) -> address(bi.first, bi.second) to bi }
        val ids = LinkedHashSet<String>()
        for (k in 0 until r.length()) r.getJSONObject(k).let { e ->
            ids += e.getString("txid")
            by[e.optString("address")]?.let { (b, i) -> bump(b, i + 1) } // anything that touched an address marks it used
        }
        ids += sent()
        (rpc.call("listunspent", 0, 9_999_999, JSONArray(), true, wallet = name) as JSONArray).let { u -> for (k in 0 until u.length()) ids += u.getJSONObject(k).getString("txid") }
        runCatching { bumpPaid(ids) }
        return ids.mapNotNull { txid ->
            txCache[txid]?.let { return@mapNotNull it }
            val t = runCatching { rpc.call("gettransaction", txid, true, wallet = name) as JSONObject }.getOrNull() ?: return@mapNotNull null
            // amount leaves change out; with the fee it is exactly what the wallet gained or lost.
            val fee = if (t.has("fee")) sats(-t.getDouble("fee")) else null
            // A mined reward still maturing has "amount" 0: what it brings is in its details. Not
            // kept until it matures, or it would stay at 0 once it does.
            val maturing = if (!t.optBoolean("generated")) 0L else t.optJSONArray("details")?.let { d ->
                (0 until d.length()).map { d.getJSONObject(it) }.filter { it.optString("category") == "immature" }.sumOf { sats(it.getDouble("amount")) }
            } ?: 0L
            // A pruned node's older coins spent here: the node's wallet never knew them, so it counts
            // only what came back (the change); what they were worth leaves the wallet too.
            var olderIn = 0L; var olderFee: Long? = null
            if (fee == null && OLDER.isNotEmpty()) runCatching {
                val p = com.kilombino.pyblockwatch.crypto.TxParse.parse(t.getString("hex"))
                val ins = p.inputs.map { OLDER["${it.txid}:${it.vout}"]?.first }
                olderIn = ins.filterNotNull().sum()
                if (ins.all { it != null } && ins.isNotEmpty()) olderFee = olderIn - p.outputs.sumOf { it.value }
            }
            val tx = Tx(txid, sats(t.getDouble("amount")) + maturing - (fee ?: 0) - olderIn, t.optInt("confirmations"), t.optLong("time"), fee ?: olderFee)
            if (tx.confirmations >= 6 && maturing == 0L) txCache[txid] = tx
            tx
        }.filter { t ->
            // A pending one that is no longer in the mempool was replaced (RBF) or dropped: not a movement.
            t.confirmations > 0 || (t.confirmations == 0 && runCatching { rpc.call("getmempoolentry", t.txid) }.isSuccess)
        }.sortedWith(compareBy({ it.confirmations > 0 }, { if (it.confirmations > 0) it.confirmations.toLong() else -it.time }))
    }

    /** The transactions [bumpPaid] last looked at: it looks again only when they change. */
    @Volatile private var paidSeen: Set<String>? = null

    /**
     * Never hand out an address a transaction of the wallet already paid, spent since or not, failed or not: the
     * counters move past them ([paidByOurs], everything the wallet knows). The address match above only sees
     * payments from others; this also sees our own outputs (a coinjoin's mixed output, a send to ourselves, change),
     * which matters after a restore, when the counters start again from what the node's wallet holds.
     */
    private fun bumpPaid(latest: Set<String>) {
        if (latest == paidSeen) return
        val paid = paidByOurs(listed(), onlyStanding = false)
        for (b in 0..1) paid.filter { it.first == b }.maxOfOrNull { it.second }?.let { bump(b, it + 1) }
        paidSeen = latest
    }

    /**
     * The ADDRESSES tab: this account's receive and change branches as the node's wallet knows them (what was
     * used, what each address holds now, the next one to hand out). See [AddressBook].
     */
    fun book(): Pair<AddressBook.Branch, AddressBook.Branch> {
        val us = utxos()
        fun bal(b: Int) = us.filter { it.branch == b }.groupBy { it.index }.mapValues { (_, l) -> l.sumOf { it.value } }
        val entries = listed()
        val paid = paidByOurs(entries, onlyStanding = true)
        val rec = AddressBook.Branch(received(entries, true) + paid.filter { it.first == 0 }.map { it.second }, bal(0), top(0))
        val chg = AddressBook.Branch(us.filter { it.branch == 1 }.map { it.index }.toSet() + paid.filter { it.first == 1 }.map { it.second }, bal(1), top(1))
        return rec to chg
    }

    /** Every movement the node's wallet lists, conflicted and abandoned ones included. */
    private fun listed(): JSONArray = rpc.call("listtransactions", "*", 1_000_000, 0, true, timeoutMs = 600_000, wallet = name) as JSONArray

    /** branch/index by scriptPubKey (hex), the whole range the node's wallet watches, both branches. */
    private val pathIndex: Map<String, Pair<Int, Int>> by lazy { HashMap<String, Pair<Int, Int>>().also { m -> for (b in 0..1) for (i in 0..RANGE) m[script(b, i).toHex()] = b to i } }
    /** What each of the wallet's transactions paid us and spent, once deep enough not to change ([OwnTx]). */
    private val ownTxCache = java.util.concurrent.ConcurrentHashMap<String, OwnTx>()
    /** Txids the node's wallet does not know (another's coin in a coinjoin): not asked again. */
    private val notOurs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The addresses (branch to index) an output of one of the wallet's transactions paid, spent since or
     * not, read from the transactions themselves: listtransactions shows a "receive" only for a payment
     * from someone else. Every output of ours in a transaction we fund counts as change for the node's
     * wallet (none of our addresses is in its address book), so a coinjoin's mixed output to our own
     * receive address, a send to ourselves, or a change output never appear there, and a transaction
     * paying only ourselves (a consolidation, a CPFP) does not appear at all. So [entries]' transactions,
     * those this server broadcast and those holding a coin are read, and the wallet's own transactions
     * they spend are followed back. [onlyStanding]: only transactions that stand (see [paidIndexes]).
     */
    fun paidByOurs(entries: JSONArray = listed(), onlyStanding: Boolean = true): Set<Pair<Int, Int>> {
        val ids = LinkedHashSet<String>()
        for (k in 0 until entries.length()) ids += entries.getJSONObject(k).getString("txid")
        ids += sent()
        (rpc.call("listunspent", 0, 9_999_999, JSONArray(), true, wallet = name) as JSONArray).let { u -> for (k in 0 until u.length()) ids += u.getJSONObject(k).getString("txid") }
        val pending = HashMap<String, Boolean>()
        return paidIndexes(ids, onlyStanding, { txid -> pending.getOrPut(txid) { inMempool(txid) } }) { txid, listed ->
            ownTxCache[txid] ?: if (!listed && txid in notOurs) null else {
                val t = runCatching { rpc.call("gettransaction", txid, true, wallet = name) as JSONObject }.getOrNull()
                if (t == null) { if (!listed) notOurs += txid; null }
                else ownTx(t.getString("hex"), t.optInt("confirmations"), pathIndex)?.also { if (it.confirmations >= 6) ownTxCache[txid] = it }
            }
        }
    }

    /** Change indexes a transaction of ours that stands paid (see [paidByOurs]). */
    fun usedChange(): Set<Int> = paidByOurs().filter { it.first == 1 }.map { it.second }.toSet()

    private fun inMempool(txid: String) = runCatching { rpc.call("getmempoolentry", txid) }.isSuccess

    /** Receive index by scriptPubKey (hex): addresses come back with the node's network prefix. */
    private val receiveIndex: Map<String, Int> by lazy { (0..RANGE).associateBy { script(0, it).toHex() } }

    /** Receive indexes [entries] show a payment from someone else to (see [receivedIndexes]). */
    private fun received(entries: JSONArray, onlyStanding: Boolean): Set<Int> {
        val pending = HashMap<String, Boolean>()
        return receivedIndexes(entries, receiveIndex, onlyStanding) { txid -> pending.getOrPut(txid) { inMempool(txid) } }
    }

    /**
     * Receive indexes that ever got anything (spent since or not), as the node's wallet saw them
     * from its rescan start: what must never be handed out again.
     */
    fun usedReceive(onlyStanding: Boolean = true): Set<Int> {
        // listreceivedbyaddress only knows the address book; an imported descriptor's addresses
        // are not in it. A payment from someone else shows in listtransactions; one from ourselves
        // (a coinjoin's mixed output, a send to ourselves) only in the transaction itself.
        val entries = listed()
        return received(entries, onlyStanding) + paidByOurs(entries, onlyStanding).filter { it.first == 0 }.map { it.second }
    }

    /**
     * A transaction's hex. getrawtransaction finds it only in the mempool or with txindex; a pruned
     * node (or one without txindex) still has every transaction of its own wallets, so those are
     * asked next: this wallet first, then the server's other node wallets (the other account).
     */
    fun rawTx(txid: String): String {
        runCatching { return rpc.call("getrawtransaction", txid) as String }
        val others = runCatching { (rpc.call("listwallets") as JSONArray).toList().map { it.toString() } }.getOrDefault(emptyList())
            .filter { it != name && it.startsWith("kilowallet") }
        for (wn in listOf(name) + others)
            runCatching { return (rpc.call("gettransaction", txid, true, wallet = wn) as JSONObject).getString("hex") }
        throw Rpc.RpcError(-5, "The node does not have transaction $txid (no txindex, and it is not one of this wallet's).")
    }
    /** The fee of [txid] while it is in the mempool, in sats; null when it is not there. */
    fun mempoolFee(txid: String): Long? = runCatching {
        sats((rpc.call("getmempoolentry", txid) as JSONObject).getJSONObject("fees").getDouble("base"))
    }.getOrNull()
    fun broadcast(hex: String): String = rpc.call("sendrawtransaction", hex) as String

    companion object {
        /** Older coins of a pruned node seen by any of this server's wallets: outpoint → (value, script), for a replacement. */
        val OLDER = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ByteArray>>()
        /** Set for a regtest/testnet node (KILOWALLET_NETWORK not "blake2b"): tests only. */
        @Volatile var testnet = false
        const val GAP = 20

        /** What [paidIndexes] keeps of a transaction the node's wallet knows: the txids its inputs spend, the addresses of ours its outputs pay (branch to index), its confirmations (negative: conflicted). */
        data class OwnTx(val spends: List<String>, val pays: Set<Pair<Int, Int>>, val confirmations: Int)

        /** [hex] read into an [OwnTx] ([paths]: branch/index by scriptPubKey hex); null if it does not parse. */
        fun ownTx(hex: String, confirmations: Int, paths: Map<String, Pair<Int, Int>>): OwnTx? = runCatching {
            val p = com.kilombino.pyblockwatch.crypto.TxParse.parse(hex)
            OwnTx(p.inputs.map { it.txid }.filter { it != COINBASE_PREV }, p.outputs.mapNotNull { paths[it.scriptPubKey.toHex()] }.toSet(), confirmations)
        }.getOrNull()

        /**
         * The addresses of ours (branch to index) that the wallet's transactions paid. Starts from [start] (the
         * wallet's listed transactions and those holding a coin) and follows each one's inputs back to the
         * wallet's own earlier transactions ([tx]: null for one the wallet does not know; `listed` says whether
         * the txid was one of [start]), so a transaction paying only ourselves, which listtransactions never
         * shows, is still read when something of ours spent its output. [onlyStanding]: only a transaction that
         * stands counts, confirmed or pending and still in the mempool ([inMempool]), as an Electrum wallet sees
         * it; false counts every one the wallet knows (a failed round's addresses were still shown in public).
         */
        fun paidIndexes(start: Collection<String>, onlyStanding: Boolean, inMempool: (String) -> Boolean,
                        tx: (txid: String, listed: Boolean) -> OwnTx?): Set<Pair<Int, Int>> {
            val out = HashSet<Pair<Int, Int>>()
            val listed = start.toHashSet()
            val seen = HashSet<String>()
            val queue = ArrayDeque(start.toList())
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (!seen.add(id)) continue
                val t = tx(id, id in listed) ?: continue
                for (i in t.spends) if (i !in seen) queue += i
                if (t.pays.isEmpty()) continue
                val stands = !onlyStanding || t.confirmations > 0 || (t.confirmations == 0 && inMempool(id))
                if (stands) out += t.pays
            }
            return out
        }
        private const val COINBASE_PREV = "0000000000000000000000000000000000000000000000000000000000000000"

        /**
         * The receive indexes [entries] (listtransactions) show a payment to. The node's wallet also keeps
         * transactions that never made it: conflicted ones (negative confirmations: a coinjoin round another
         * member double-spent, a payment replaced by RBF), abandoned ones, and pending ones the mempool
         * dropped. None of them paid the address, and an Electrum wallet never sees them: not used, for the
         * list. [onlyStanding] false keeps them: an address a broadcast transaction showed is never handed out again.
         */
        fun receivedIndexes(entries: JSONArray, receiveIndex: Map<String, Int>, onlyStanding: Boolean = true, inMempool: (String) -> Boolean): Set<Int> {
            val pending = HashMap<String, Boolean>()
            return (0 until entries.length()).mapNotNull { k ->
                val e = entries.getJSONObject(k)
                if (e.optString("category") !in setOf("receive", "generate", "immature")) return@mapNotNull null
                val conf = e.optInt("confirmations", 0)
                if (onlyStanding && (conf < 0 || e.optBoolean("abandoned"))) return@mapNotNull null
                if (onlyStanding && conf == 0 && !pending.getOrPut(e.optString("txid")) { inMempool(e.optString("txid")) }) return@mapNotNull null
                val a = e.optString("address")
                val sw = com.kilombino.pyblockwatch.crypto.Bech32.decodeSegwit(a.substring(0, a.lastIndexOf('1').coerceAtLeast(0)), a) ?: return@mapNotNull null
                val op = if (sw.witnessVersion == 0) 0x00 else 0x50 + sw.witnessVersion
                receiveIndex[(byteArrayOf(op.toByte(), sw.program.size.toByte()) + sw.program).toHex()]
            }.toSet()
        }
        const val RANGE = 999

        fun sats(btc: Double): Long = Math.round(btc * 1e8)

        /** The lowest block a pruned node still has, or null when it is not pruned. */
        fun pruneHeight(rpc: Rpc): Int? = runCatching {
            val info = rpc.call("getblockchaininfo") as JSONObject
            if (info.optBoolean("pruned")) info.optInt("pruneheight") else null
        }.getOrNull()

        /**
         * A rescan start the node can serve: a pruned node has no blocks below its prune height,
         * and a rescan reaching into them fails ("Rescan failed … pruning"). The node starts 2 hours
         * (TIMESTAMP_WINDOW) before the time given, so the floor is the time of a block safely above
         * the prune height plus those 2 hours. Unpruned: unchanged.
         */
        fun clampSince(rpc: Rpc, since: Long): Long {
            val ph = pruneHeight(rpc) ?: return since
            return runCatching {
                val tip = rpc.height()
                val h = minOf(tip, ph + 12)
                val t = (rpc.call("getblockheader", rpc.call("getblockhash", h) as String) as JSONObject).getLong("time")
                maxOf(since, t + 7200 + 600)
            }.getOrDefault(since)
        }

        fun toVersion(key: String, v: Int): String {
            val raw = Base58.decodeChecked(key)
            raw[0] = (v ushr 24).toByte(); raw[1] = (v ushr 16).toByte(); raw[2] = (v ushr 8).toByte(); raw[3] = v.toByte()
            return Base58.encodeChecked(raw)
        }

        private fun JSONArray.toList(): List<Any> = (0 until length()).map { get(it) }
    }
}
