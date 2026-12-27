package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.crypto.Address
import com.kilombino.pyblockwatch.crypto.Bip32
import com.kilombino.pyblockwatch.crypto.Hashes
import com.kilombino.pyblockwatch.crypto.Hashes.toHex
import com.kilombino.pyblockwatch.crypto.ScriptType
import com.kilombino.pyblockwatch.crypto.TxParse
import com.kilombino.pyblockwatch.data.AddressRow
import com.kilombino.pyblockwatch.data.JamLedger
import com.kilombino.pyblockwatch.data.JoinMarket
import com.kilombino.pyblockwatch.data.Scanner
import com.kilombino.pyblockwatch.data.TxConf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 🫙 JAM, the app's third wallet: a JoinMarket (Jam) wallet watched read-only, from Jam's export
 * (`kilowallet-jm:v1:{…}`, [JoinMarket.parse]). Its five jars and its fidelity bonds go into a
 * watch-only descriptor wallet of the node (`kilowallet-jm-…`, named after the whole set, so an
 * import with a new bond makes a new one, as the app's JamWatch.rpcNode): each jar's receive and
 * change branches (wpkh of its account key, public only) and each bond's address (addr()). No
 * private key ever reaches this server: it cannot sign.
 *
 * What the app works out from the transactions it fetched, this does from the node wallet's own
 * transactions (gettransaction: no txindex needed, pruned node included), with the app's code:
 * the coins of each jar and the maker earnings ([JamLedger]), each bond's state, value and alerts
 * ([JoinMarket]).
 */
class JamWallet(private val dir: File, private val rpc: Rpc, val export: JoinMarket.Export) {
    private val stateFile = File(dir, "jam-state.json")

    /** The jars' keys as the node reads them: xpub on mainnet, tpub on a test network. */
    private val descKeys = export.xpubs.map { NodeWallet.toVersion(it.trim(), if (NodeWallet.testnet) 0x043587CF else 0x0488B21E) }
    private val accounts = export.xpubs.map { JoinMarket.parseKey(it) }
    /** Each jar's key fingerprint, as the node writes it in a descriptor's origin ([fp/branch/index]). */
    private val jarOfFingerprint: Map<String, Int> = accounts.mapIndexed { jar, k -> Hashes.hash160(k.pubkey()).copyOf(4).toHex() to jar }.toMap()
    val bonds = JoinMarket.bondScripts(export)

    private fun descriptors(): List<Pair<String, Boolean>> =
        descKeys.flatMap { k -> listOf("wpkh($k/0/*)" to false, "wpkh($k/1/*)" to true) } + bonds.map { "addr(${it.address})" to false }

    val name: String = "kilowallet-jm-" + Hashes.sha256(descriptors().joinToString(",") { it.first }.toByteArray()).toHex().take(10)

    // ------------------------------------------------------------------ the node's wallet

    /**
     * The node has this wallet loaded, made and imported the first time. [rescanFrom]: unix time to
     * look back from (clamped to what a pruned node still has), or null for "from the oldest coin it
     * holds" ([autoSince]); with nothing found, from now.
     */
    fun ensure(rescanFrom: Long?) {
        val loaded = (rpc.call("listwallets") as JSONArray).let { a -> (0 until a.length()).map { a.getString(it) } }
        if (name in loaded) return
        if (runCatching { rpc.call("loadwallet", name) }.isSuccess) return
        val from = (rescanFrom ?: runCatching { autoSince() }.getOrNull())?.let { NodeWallet.clampSince(rpc, it) }
        rpc.call("createwallet", name, true, true, "", false, true, true) // watch-only, blank, descriptors, load on startup
        val req = JSONArray()
        for ((d, internal) in descriptors()) {
            val o = JSONObject().put("desc", withChecksum(d)).put("timestamp", from ?: "now")
            if (!d.startsWith("addr(")) o.put("range", JSONArray().put(0).put(NodeWallet.RANGE)).put("internal", internal).put("active", false)
            req.put(o)
        }
        rpc.call("importdescriptors", req, timeoutMs = 6 * 3_600_000, wallet = name)
    }

    private fun withChecksum(d: String): String = (rpc.call("getdescriptorinfo", d) as JSONObject).getString("descriptor")

    /** The oldest coin the jars and bonds still hold (scantxoutset), less a margin: where to look back from. */
    fun autoSince(): Long? {
        val r = scan()
        val u = r.getJSONArray("unspents")
        val minH = (0 until u.length()).map { u.getJSONObject(it).getInt("height") }.filter { it > 0 }.minOrNull() ?: return null
        val from = maxOf(minH - 6, NodeWallet.pruneHeight(rpc) ?: 0)
        return (rpc.call("getblockheader", rpc.call("getblockhash", from) as String) as JSONObject).getLong("time") - 7200
    }

    /** The jars' and bonds' coins in the node's UTXO set; on a pruned node, kept for [olderCoins]. */
    private fun scan(): JSONObject {
        val desc = JSONArray()
        for ((d, _) in descriptors()) desc.put(if (d.startsWith("addr(")) d else JSONObject().put("desc", d).put("range", NodeWallet.RANGE))
        var r: JSONObject? = null
        for (i in 0 until 60) {   // one scan at a time on the node
            r = runCatching { rpc.call("scantxoutset", "start", desc, timeoutMs = 3_600_000) as JSONObject }.getOrNull()
            if (r != null) break
            Thread.sleep(20_000)
        }
        r ?: error("the node's UTXO set could not be scanned")
        if (NodeWallet.pruneHeight(rpc) != null) {
            val st = state(); st.put("older", JSONObject().put("wallet", name).put("unspents", r.getJSONArray("unspents"))); saveState(st)
        }
        return r
    }

    /**
     * A pruned node: coins received before its prune height, which its wallet's rescan can't reach
     * (as NodeWallet.olderCoins), from the scan, each still unspent (gettxout): (txid, vout, value,
     * script hex, descriptor, height). Their transactions are gone, so they add no movements.
     */
    private fun olderCoins(known: Set<String>): List<JSONObject> {
        if (NodeWallet.pruneHeight(rpc) == null) return emptyList()
        val o = state().optJSONObject("older")?.takeIf { it.optString("wallet") == name }
            ?: run { if (!olderScanning) { olderScanning = true; Thread { runCatching { scan() }; olderScanning = false }.apply { isDaemon = true }.start() }; return emptyList() }
        val a = o.getJSONArray("unspents")
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { u ->
            "${u.getString("txid")}:${u.getInt("vout")}" !in known && runCatching { rpc.txOut(u.getString("txid"), u.getInt("vout")) != null }.getOrDefault(false)
        }
    }
    @Volatile private var olderScanning = false

    fun scanning(): Boolean = runCatching {
        val info = rpc.call("getwalletinfo", wallet = name) as JSONObject
        info.opt("scanning").let { it != null && it != false && it.toString() != "false" }
    }.getOrDefault(false)

    fun unload() { runCatching { rpc.call("unloadwallet", name) } }

    // ------------------------------------------------------------------ addresses

    private data class Place(val jar: Int, val branch: Int, val index: Int)
    private val places = ConcurrentHashMap<String, Place>()      // address → place, from the node
    private val scripts = ConcurrentHashMap<Long, ByteArray>()     // (jar, branch, index) → script
    private val branchKeys = accounts.map { a -> arrayOf(Bip32.deriveChild(a, 0), Bip32.deriveChild(a, 1)) }

    private fun script(jar: Int, branch: Int, index: Int): ByteArray =
        scripts.getOrPut((jar.toLong() shl 40) or (branch.toLong() shl 32) or index.toLong()) {
            Address.scriptPubKey(Bip32.deriveChild(branchKeys[jar][branch], index).pubkey(), ScriptType.P2WPKH)
        }

    /** "[fp/branch/index]" in a descriptor the node gives back → where it is. */
    private fun placeOfDesc(desc: String): Place? {
        val m = Regex("\\[([0-9a-f]{8})/(\\d+)/(\\d+)]").find(desc) ?: return null
        val jar = jarOfFingerprint[m.groupValues[1]] ?: return null
        return Place(jar, m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }

    private fun placeOf(address: String): Place? = places[address] ?: runCatching {
        val i = rpc.call("getaddressinfo", address, wallet = name) as JSONObject
        if (!i.optBoolean("ismine") && !i.optBoolean("iswatchonly")) null
        else placeOfDesc(i.optString("desc")) ?: placeOfDesc(i.optString("parent_desc"))
    }.getOrNull()?.also { places[address] = it }

    // ------------------------------------------------------------------ what it holds

    /** A bond's state as the app shows it, worked out from the node wallet. */
    class View(
        val total: Long, val unconfirmed: Long, val bondTotal: Long,
        val coins: List<JamLedger.Coin>, val complete: Boolean,
        val earnings: JamLedger.Earnings,
        val bondStates: List<JoinMarket.BondState>,
        /** Per transaction, newest first: confirmations, time, what it did to each jar (bonds apart, key -1). */
        val moves: List<Move>,
        val height: Int,
        /**
         * ADDRESSES (1.8.0): every address looked at, jar by jar, receive then change, and the bonds' (branch 2), each
         * with how many of the wallet's transactions paid it ([AddressRow.txCount]) and what it holds now.
         */
        val rows: List<AddressRow> = emptyList(),
        /** MINED (1.8.0): mined rewards still maturing, as the node lists them (out of [coins] and of the balance). */
        val maturing: List<Maturing> = emptyList(),
    )
    class Maturing(val coin: Maturity.Coin, val address: String, val path: String, val jar: Int?)
    class Move(val txid: String, val confirmations: Int, val time: Long, val net: Long, val jars: Map<Int, Long>, val fee: Long?)

    private class WTx(val txid: String, val confirmations: Int, val time: Long, val blockTime: Long?, val tx: TxParse.Tx, val fee: Long?)
    private val txCache = ConcurrentHashMap<String, WTx>()

    private fun walletTx(txid: String): WTx? {
        txCache[txid]?.let { return it }
        val t = runCatching { rpc.call("gettransaction", txid, true, wallet = name) as JSONObject }.getOrNull() ?: return null
        val conf = t.optInt("confirmations")
        // A pending one no longer in the mempool was replaced or dropped: not a movement.
        if (conf < 0 || (conf == 0 && runCatching { rpc.call("getmempoolentry", txid) }.isFailure)) return null
        val w = WTx(txid, conf, t.optLong("time"), if (t.has("blocktime")) t.getLong("blocktime") else null,
            TxParse.parse(t.getString("hex")), if (t.has("fee")) NodeWallet.sats(-t.getDouble("fee")) else null)
        if (conf >= 6) txCache[txid] = w
        return w
    }

    fun view(): View {
        val tip = rpc.height()
        val unspent = rpc.call("listunspent", 0, 9_999_999, JSONArray(), true, wallet = name) as JSONArray
        val list = rpc.call("listtransactions", "*", 100_000, 0, true, timeoutMs = 300_000, wallet = name) as JSONArray
        // How far each jar's branches are used: from the coins' descriptors and the addresses that received.
        val top = Array(5) { IntArray(2) }
        fun note(p: Place?) { if (p != null && p.jar in 0..4 && p.branch in 0..1) top[p.jar][p.branch] = maxOf(top[p.jar][p.branch], p.index + 1) }
        val ids = LinkedHashSet<String>()
        for (k in 0 until list.length()) list.getJSONObject(k).let { e ->
            ids += e.getString("txid")
            val a = e.optString("address")
            if (a.isNotEmpty() && e.optString("category") in setOf("receive", "generate", "immature")) note(placeOf(a))
        }
        for (k in 0 until unspent.length()) unspent.getJSONObject(k).let { u ->
            ids += u.getString("txid")
            val p = placeOfDesc(u.optString("desc"))
            if (p != null) { note(p); places[u.optString("address")] = p }
        }
        val txs = ids.mapNotNull { walletTx(it) }
        val byId = txs.associateBy { it.txid }
        // Every address up to what is used plus the gap, and the bonds: the rows the app's JamLedger reads.
        val rows = ArrayList<AddressRow>()
        val placeOfScript = HashMap<String, Place>()
        for (jar in 0..4) for (b in 0..1) for (i in 0 until top[jar][b] + GAP) {
            val sp = script(jar, b, i)
            placeOfScript[sp.toHex()] = Place(jar, b, i)
            rows += AddressRow(b, i, Spend.addressOf(sp), "m/84'/${export.coinType}'/$jar'/$b/$i", Address.electrumScriptHash(sp), jar = jar)
        }
        val bondScriptHex = bonds.associate { s -> JoinMarket.p2wsh(JoinMarket.bondScript(JoinMarket.bondPubkey(accounts[0], s.bond.timenumber), s.bond.locktime)).toHex() to s }
        for (s in bonds) rows += AddressRow(JoinMarket.BOND_BRANCH, s.bond.timenumber, s.address, s.path, s.scriptHash, jar = 0)
        val rowByScriptHash = rows.associateBy { it.scriptHash }
        fun rowOf(sp: ByteArray) = rowByScriptHash[Address.electrumScriptHash(sp)]

        val confs = txs.map { TxConf(it.txid, it.confirmations, it.confirmations == 0) }
        val lookup: (String) -> TxParse.Tx? = { id -> byId[id]?.tx }
        val earnings = JamLedger.makerEarnings(rows, confs, lookup)

        // The coins: what the node lists as unspent (the mempool included), placed in their jar.
        val coins = (0 until unspent.length()).mapNotNull { k ->
            val u = unspent.getJSONObject(k)
            val sp = Hashes.hexToBytes(u.getString("scriptPubKey"))
            val row = rowOf(sp) ?: placeOfScript[sp.toHex()]?.let { p -> AddressRow(p.branch, p.index, u.optString("address"), "m/84'/${export.coinType}'/${p.jar}'/${p.branch}/${p.index}", "", jar = p.jar) }
                ?: placeOfDesc(u.optString("desc"))?.let { p -> AddressRow(p.branch, p.index, u.optString("address"), "m/84'/${export.coinType}'/${p.jar}'/${p.branch}/${p.index}", "", jar = p.jar) }
                ?: return@mapNotNull null
            val c = u.getInt("confirmations")
            JamLedger.Coin(u.getString("txid"), u.getInt("vout"), NodeWallet.sats(u.getDouble("amount")), u.optString("address", row.address),
                row.path, row.jar, row.chainIndex, c, c <= 0, byId[u.getString("txid")]?.tx?.let { Scanner.isCoinbase(it) } ?: false)
        }.toMutableList()
        // A pruned node: the coins older than its blocks, from the UTXO set (no movements for them).
        val knownOps = coins.map { "${it.txid}:${it.vout}" }.toSet()
        val olderTimes = HashMap<String, Long>()
        for (u in olderCoins(knownOps)) {
            val sp = Hashes.hexToBytes(u.getString("scriptPubKey"))
            val row = rowOf(sp) ?: placeOfScript[sp.toHex()]?.let { p -> AddressRow(p.branch, p.index, "", "m/84'/${export.coinType}'/${p.jar}'/${p.branch}/${p.index}", "", jar = p.jar) }
                ?: placeOfDesc(u.optString("desc"))?.let { p -> AddressRow(p.branch, p.index, "", "m/84'/${export.coinType}'/${p.jar}'/${p.branch}/${p.index}", "", jar = p.jar) }
                ?: continue
            val h = u.optInt("height")
            val conf = if (h > 0) tip - h + 1 else 0
            val addr = bonds.firstOrNull { it.scriptHash == Address.electrumScriptHash(sp) }?.address ?: row.address.ifEmpty { Spend.addressOf(sp) }
            coins += JamLedger.Coin(u.getString("txid"), u.getInt("vout"), NodeWallet.sats(u.getDouble("amount")), addr, row.path, row.jar, row.chainIndex, conf, conf <= 0)
            if (h > 0) runCatching { olderTimes[u.getString("txid")] = (rpc.call("getblockheader", rpc.call("getblockhash", h) as String) as JSONObject).getLong("time") }
        }
        coins.sortByDescending { it.value }

        // The bonds: the largest coin at each bond's address is the bond (as JoinMarket counts it).
        val bondStates = bonds.map { s ->
            val at = coins.filter { it.bond && it.address.equals(s.address, true) }
            val best = at.maxByOrNull { it.value }
            val bt = best?.let { byId[it.txid]?.blockTime ?: olderTimes[it.txid] }
            val used = at.isNotEmpty() || txs.any { t -> t.tx.outputs.any { o -> bondScriptHex.containsKey(o.scriptPubKey.toHex()) && bondScriptHex[o.scriptPubKey.toHex()] == s } }
            JoinMarket.BondState(s, value = best?.value, txid = best?.let { "${it.txid}:${it.vout}" },
                height = best?.takeIf { it.confirmations > 0 }?.let { tip - it.confirmations + 1 } ?: 0,
                confirmationTime = if (best != null && best.confirmations > 0) bt else null,
                extraValue = at.sumOf { it.value } - (best?.value ?: 0), everUsed = used)
        }

        // Each movement split by jar (the bonds under -1), from the transactions themselves.
        fun prevOut(i: TxParse.In): TxParse.Out? = byId[i.txid]?.tx?.outputs?.getOrNull(i.vout)
        val moves = txs.map { t ->
            val nets = HashMap<Int, Long>()
            fun add(sp: ByteArray, v: Long) {
                val r = rowOf(sp) ?: placeOfScript[sp.toHex()]?.let { AddressRow(it.branch, it.index, "", "", "", jar = it.jar) } ?: return
                val key = if (r.chainIndex == JoinMarket.BOND_BRANCH) -1 else (r.jar ?: return)
                nets[key] = (nets[key] ?: 0L) + v
            }
            t.tx.outputs.forEach { add(it.scriptPubKey, it.value) }
            t.tx.inputs.forEach { i -> prevOut(i)?.let { add(it.scriptPubKey, -it.value) } }
            Move(t.txid, t.confirmations, t.blockTime ?: t.time, nets.values.sum(), nets.filterValues { it != 0L }, t.fee)
        }.sortedWith(compareBy({ it.confirmations > 0 }, { if (it.confirmations > 0) it.confirmations.toLong() else -it.time }))

        // MINED: rewards still maturing (listunspent leaves them out), from the node's own list.
        val maturing = (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optString("category") == "immature" }
            .distinctBy { it.getString("txid") to it.optInt("vout") }.mapNotNull { e ->
                val a = e.optString("address"); val p = placeOf(a)
                Maturing(Maturity.Coin(e.getString("txid"), e.optInt("vout"), NodeWallet.sats(e.getDouble("amount")), e.optInt("blockheight")),
                    a, p?.let { "m/84'/${export.coinType}'/${it.jar}'/${it.branch}/${it.index}" } ?: "", p?.jar)
            }

        // ADDRESSES: which addresses a standing transaction of the wallet paid, and what each holds now.
        val paid = HashMap<String, Int>()
        for (t in txs) for (o in t.tx.outputs) rowOf(o.scriptPubKey)?.let { r -> paid[r.scriptHash] = (paid[r.scriptHash] ?: 0) + 1 }
        // By derivation path: the node writes a test network's addresses with its own prefix, the rows with the app's.
        val held = coins.groupBy { it.path }.mapValues { (_, l) -> l.filter { !it.pending }.sumOf { it.value } to l.filter { it.pending }.sumOf { it.value } }
        // A mined reward still maturing is the address's too (the app counts it in COINS and MINED).
        val maturingAt = maturing.groupBy { it.path }.mapValues { (_, l) -> l.sumOf { it.coin.value } }
        val shown = rows.map { r -> val (c, u) = held[r.path] ?: (0L to 0L); r.copy(confirmed = c + (maturingAt[r.path] ?: 0L), unconfirmed = u, txCount = paid[r.scriptHash] ?: 0) }

        val total = coins.sumOf { it.value }
        return View(total, coins.filter { it.pending }.sumOf { it.value }, coins.filter { it.bond }.sumOf { it.value },
            coins, true, earnings, bondStates, moves, tip, shown, maturing)
    }

    // ------------------------------------------------------------------ bond alerts

    /**
     * The bond alerts due now, each kind once per bond coin (a renewed bond is a new coin and is told
     * about again), as the app's JamWatch.alerts: [emit] gets each one's title and text.
     */
    @Synchronized fun alerts(states: List<JoinMarket.BondState>, now: Long, emit: (String, String) -> Unit): List<String> {
        val st = state()
        val done = st.optJSONArray("alerted") ?: JSONArray()
        val seen = (0 until done.length()).map { done.getString(it) }.toMutableSet()
        val fired = ArrayList<String>()
        for (s in states) {
            val alert = JoinMarket.alertFor(s, now) ?: continue
            val key = "${s.txid}_${alert.name}"
            if (key in seen) continue
            val amount = s.value ?: continue
            val (title, text) = alertText(alert, amount, s.locktime, now)
            emit(title, text)
            seen += key; fired += key
        }
        if (fired.isNotEmpty()) { st.put("alerted", JSONArray(seen.toList())); saveState(st) }
        return fired
    }

    private fun state(): JSONObject = runCatching { JSONObject(stateFile.readText()) }.getOrDefault(JSONObject())
    private fun saveState(o: JSONObject) { val tmp = File(dir, "jam-state.json.tmp"); tmp.writeText(o.toString()); tmp.renameTo(stateFile) }

    companion object {
        const val GAP = 20

        /** The app's notification texts (Notifier.bondUnlocksSoon / bondUnlocked / bondValueZero). */
        fun alertText(alert: JoinMarket.Alert, amount: Long, locktime: Long, now: Long): Pair<String, String> {
            val sats = "%,d".format(java.util.Locale.ROOT, amount).replace(',', ' ')
            val day = JoinMarket.date(locktime)
            return when (alert) {
                JoinMarket.Alert.UNLOCKS_SOON -> {
                    val days = ((locktime - now + 86_399) / 86_400).toInt()
                    (if (days == 1) "Fidelity bond unlocks tomorrow" else "Fidelity bond unlocks in $days days") to
                        "$sats sats locked until $day. Then spend or renew it from Jam."
                }
                JoinMarket.Alert.UNLOCKED -> "Fidelity bond unlocked" to "$sats sats, locked until $day: spend or renew it from Jam."
                JoinMarket.Alert.VALUE_ZERO -> "Fidelity bond no longer counts" to
                    "$sats sats: its value is now zero. Renew it from Jam to keep being picked as a maker."
            }
        }
    }
}
