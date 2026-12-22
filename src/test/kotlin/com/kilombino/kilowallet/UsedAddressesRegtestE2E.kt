package com.kilombino.kilowallet

import com.kilombino.kilowallet.AddressBook.Kind
import com.kilombino.pyblockwatch.crypto.ScriptType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The ADDRESSES labels against a real regtest node, scenario by scenario, compared with what an Electrum
 * wallet (the app) sees: an address is used when a transaction that stands (in a block of the main chain or
 * in the mempool) paid it, and funded while it holds an unspent output. A throwaway node only:
 * KW_REGTEST_RPC=http://127.0.0.1:29443 KW_REGTEST_BITCOIND=<bitcoind> KW_REGTEST_DATADIR=<datadir> (rpc user/pass kw/kw).
 */
class UsedAddressesRegtestE2E {
    private val url = System.getenv("KW_REGTEST_RPC")
    private val bitcoind = System.getenv("KW_REGTEST_BITCOIND")
    private val datadir = System.getenv("KW_REGTEST_DATADIR")
    private lateinit var rpc: Rpc
    private val rows = mutableListOf<String>()

    private fun w(name: String, m: String, vararg p: Any?) = rpc.call(m, *p, wallet = name)
    private lateinit var minerAddr: String
    private fun mine(n: Int = 1) { rpc.call("generatetoaddress", n, minerAddr) }
    private fun btc(sats: Long) = java.math.BigDecimal(sats).movePointLeft(8)

    @Test fun labelsMatchWhatAnElectrumWalletSees() {
        assumeTrue("set KW_REGTEST_RPC, KW_REGTEST_BITCOIND, KW_REGTEST_DATADIR (a throwaway regtest node only)", url != null && bitcoind != null && datadir != null)
        rpc = Rpc(url!!, "kw", "kw", null)
        require((rpc.call("getblockchaininfo") as JSONObject).getString("chain") == "regtest")
        // Start from a node in its normal mode (an earlier run may have stopped while it ran without broadcasting).
        rpc.call("stop"); Thread.sleep(4000)
        ProcessBuilder(bitcoind, "-datadir=$datadir", "-daemon").inheritIO().start().waitFor()
        for (k in 0 until 60) { if (runCatching { rpc.call("getblockcount") }.isSuccess) break; Thread.sleep(1000) }
        NodeWallet.testnet = true
        val tag = System.currentTimeMillis().toString().takeLast(6)
        val miner = "miner$tag"; val signer = "signer$tag"
        rpc.call("createwallet", miner, false, false, "", false, true, true)
        rpc.call("createwallet", signer, false, false, "", false, true, true)
        minerAddr = w(miner, "getnewaddress") as String
        mine(110)

        // The account the server watches: the signer's own BIP84 account, public only.
        val ds = (w(signer, "listdescriptors") as JSONObject).getJSONArray("descriptors")
        val pub = (0 until ds.length()).map { ds.getJSONObject(it).getString("desc") }.first { it.startsWith("wpkh(") && "/0/*" in it }
        val tpub = Regex("\\]([tv]pub[1-9A-HJ-NP-Za-km-z]+)/0/\\*").find(pub)!!.groupValues[1]
        val dir = Files.createTempDirectory("kw-used-e2e").toFile()
        var nw = NodeWallet(dir, rpc, NodeWallet.toVersion(tpub, 0x0488B21E), ScriptType.P2WPKH)
        nw.ensure(null)
        fun addrs(b: Int): List<String> {
            val d = (rpc.call("getdescriptorinfo", "wpkh($tpub/$b/*)") as JSONObject).getString("descriptor")
            return (rpc.call("deriveaddresses", d, JSONArray().put(0).put(60)) as JSONArray).let { a -> (0 until a.length()).map { a.getString(it) } }
        }
        val rec = addrs(0); val chg = addrs(1)
        val byAddr = rec.withIndex().associate { (i, a) -> a to (0 to i) } + chg.withIndex().associate { (i, a) -> a to (1 to i) }

        /** What an Electrum wallet sees: per branch, the indexes some standing transaction paid, and those holding a coin. */
        fun truth(): Pair<Map<Int, Set<Int>>, Map<Int, Set<Int>>> {
            val used = mapOf(0 to HashSet<Int>(), 1 to HashSet<Int>()); val funded = mapOf(0 to HashSet<Int>(), 1 to HashSet<Int>())
            val txs = ArrayList<JSONObject>()
            val tip = rpc.call("getblockcount") as Int
            for (h in 1..tip) { val b = rpc.call("getblock", rpc.call("getblockhash", h), 2) as JSONObject; val t = b.getJSONArray("tx"); for (k in 0 until t.length()) txs += t.getJSONObject(k) }
            val mp = rpc.call("getrawmempool") as JSONArray
            for (k in 0 until mp.length()) txs += rpc.call("getrawtransaction", mp.getString(k), true) as JSONObject
            for (t in txs) { val vo = t.getJSONArray("vout"); for (k in 0 until vo.length()) {
                val o = vo.getJSONObject(k); val a = o.getJSONObject("scriptPubKey").optString("address")
                val (b, i) = byAddr[a] ?: continue
                used[b]!! += i
                if (rpc.call("gettxout", t.getString("txid"), o.getInt("n"), true) is JSONObject) funded[b]!! += i
            } }
            return used to funded
        }

        var lastNext = -1
        fun check(scenario: String, expect: String) {
            rpc.call("syncwithvalidationinterfacequeue") // the wallets have seen every transaction the node has
            val (r, c) = nw.book()
            val slots = AddressBook.slots(listOf(Triple(false, r, c)), false, 20)
            val (tu, tf) = truth()
            for (b in 0..1) {
                val s = slots.filter { it.branch == b && it.kind != Kind.FRESH }
                val used = s.filter { it.kind == Kind.USED || it.kind == Kind.FUNDED }.map { it.index }.toSet()
                val funded = s.filter { it.kind == Kind.FUNDED }.map { it.index }.toSet()
                assertEquals("$scenario: used on branch $b", tu[b], used)
                assertEquals("$scenario: funded on branch $b", tf[b], funded)
            }
            // As the app: change listed up to its last used index only.
            val chgListed = slots.filter { it.branch == 1 }.map { it.index }
            assertEquals("$scenario: change listed", (0 until ((tu[1]!!.maxOrNull() ?: -1) + 1)).toList(), chgListed)
            // The next receive address never goes back, and never onto one a broadcast transaction showed
            // (read as the page does: its state lists the movements, then the receive address).
            nw.transactions()
            val next = nw.receive().first
            assertTrue("$scenario: next receive $next went back from $lastNext", next >= lastNext)
            val shown = nw.usedReceive(onlyStanding = false)
            assertTrue("$scenario: next receive $next is one a transaction showed ($shown)", next !in shown && next > (shown.maxOrNull() ?: -1))
            lastNext = next
            val line = "$scenario | $expect | rec used=${tu[0]!!.sorted()} funded=${tf[0]!!.sorted()} · chg used=${tu[1]!!.sorted()} funded=${tf[1]!!.sorted()} | next=$next | OK"
            rows += line; println(line)
        }

        /** A coin of ours at [addr]: outpoint and value (sats). */
        data class Coin(val txid: String, val vout: Int, val sats: Long)
        fun coinAt(addr: String): Coin {
            val u = w(signer, "listunspent", 0, 9999, JSONArray().put(addr)) as JSONArray
            val o = u.getJSONObject(0); return Coin(o.getString("txid"), o.getInt("vout"), Math.round(o.getDouble("amount") * 1e8))
        }
        /** Spends [coin] (signed by the signer, which holds the keys): [pay] sats to [to], the rest less [fee] to [change]. */
        fun send(coin: Coin, to: String, pay: Long, change: String?, fee: Long): String {
            val ins = JSONArray().put(JSONObject().put("txid", coin.txid).put("vout", coin.vout))
            val outs = JSONArray().put(JSONObject().put(to, btc(pay)))
            if (change != null) outs.put(JSONObject().put(change, btc(coin.sats - pay - fee)))
            val psbt = rpc.call("createpsbt", ins, outs, 0, true) as String
            val signed = (w(signer, "walletprocesspsbt", psbt) as JSONObject).getString("psbt")
            return rpc.call("sendrawtransaction", (rpc.call("finalizepsbt", signed) as JSONObject).getString("hex")) as String
        }
        val ext = w(miner, "getnewaddress") as String

        check("S0 empty", "nothing used")

        // S1: two payments received.
        w(miner, "sendtoaddress", rec[0], 1.0); w(miner, "sendtoaddress", rec[1], 0.5); mine()
        check("S1 receive", "rec 0,1 funded")

        // S2: a send of ours with change to the next change index (as Spend does), noted as sent.
        val (c0, _) = nw.freshChange()
        val s2 = send(coinAt(rec[0]), ext, 30_000_000, chg[c0], 1_000); nw.noteSent(s2); mine()
        check("S2 send+change", "rec 0 used, chg 0 funded")

        // S3: reservations that never became transactions (coinjoin seats, sends abandoned before broadcast).
        repeat(5) { nw.freshChange() }; repeat(3) { nw.reserveReceive() }
        check("S3 reserved only", "no new used; chg 1-5 not listed")

        // S4: RBF bump of a send (the replacement keeps the same change address).
        val c6 = nw.freshChange().first
        val s4 = send(coinAt(chg[c0]), ext, 10_000_000, chg[c6], 300); nw.noteSent(s4)
        check("S4a pending send", "chg $c6 funded (mempool)")
        val bumped = (w(signer, "bumpfee", s4) as JSONObject).getString("txid"); nw.noteSent(bumped); mine()
        check("S4b bumped+mined", "chg $c6 funded, chg $c0 used")

        // S5: a send replaced by one paying ANOTHER change index: the first one's change was never paid.
        val c7 = nw.freshChange().first; val c8 = nw.freshChange().first
        val coin6 = coinAt(chg[c6])
        val s5a = send(coin6, ext, 5_000_000, chg[c7], 300); nw.noteSent(s5a)
        val s5b = send(coin6, ext, 5_000_000, chg[c8], 5_000); nw.noteSent(s5b); mine()
        check("S5 replaced to other change", "chg $c7 NOT used (conflicted), chg $c8 funded")

        // S6: a failed Kilojoin round: our coin and a peer's, outputs to a reserved receive address and our change;
        // broadcast, then the peer double-spends its own input and that wins.
        val mixedIdx = nw.reserveReceive().first; val c9 = nw.freshChange().first
        val ours = coinAt(rec[1])
        val pu = (w(miner, "listunspent", 1, 9999) as JSONArray).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.first { it.getDouble("amount") >= 0.3 }
        val peerIn = pu.getString("txid") to pu.getInt("vout"); val peerAmt = Math.round(pu.getDouble("amount") * 1e8)
        val ins = JSONArray().put(JSONObject().put("txid", ours.txid).put("vout", ours.vout)).put(JSONObject().put("txid", peerIn.first).put("vout", peerIn.second))
        val outs = JSONArray().put(JSONObject().put(rec[mixedIdx], 0.2)).put(JSONObject().put(chg[c9], 0.29))
            .put(JSONObject().put(w(miner, "getnewaddress") as String, 0.2)).put(JSONObject().put(w(miner, "getnewaddress") as String, btc(peerAmt - 20_000_000 - 10_000)))
        val p0 = rpc.call("createpsbt", ins, outs, 0, true) as String
        val p1 = (w(signer, "walletprocesspsbt", p0) as JSONObject).getString("psbt")
        val p2 = (w(miner, "walletprocesspsbt", p1) as JSONObject).getString("psbt")
        val round = rpc.call("sendrawtransaction", (rpc.call("finalizepsbt", p2) as JSONObject).getString("hex")) as String
        nw.book() // the page polled while the round was pending
        val ds6 = rpc.call("createrawtransaction", JSONArray().put(JSONObject().put("txid", peerIn.first).put("vout", peerIn.second)),
            JSONObject().put(w(miner, "getnewaddress") as String, btc(peerAmt - 3_000_000)), 0, true) as String
        val ds6s = (w(miner, "signrawtransactionwithwallet", ds6) as JSONObject).getString("hex")
        rpc.call("sendrawtransaction", ds6s, 0); mine()
        val conf = (w(nw.name, "gettransaction", round, true) as JSONObject).getInt("confirmations")
        assertTrue("the round is conflicted ($conf)", conf < 0)
        check("S6 failed round", "rec $mixedIdx + chg $c9 NOT used; rec 1 funded again")
        assertTrue("S6: a failed round's address is never handed to another round", mixedIdx in nw.usedReceive(onlyStanding = false))

        // S6b: a round that went through: the mixed output to our own receive address (the node's wallet never lists it
        // as a "receive": every output of ours in a transaction we fund is "change" to it), then spent.
        val okIdx = nw.reserveReceive().first; val c9b = nw.freshChange().first
        val ours2 = coinAt(rec[1])
        val pu2 = (w(miner, "listunspent", 1, 9999) as JSONArray).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.first { it.getDouble("amount") >= 0.3 }
        val peer2 = Math.round(pu2.getDouble("amount") * 1e8)
        val ins2 = JSONArray().put(JSONObject().put("txid", ours2.txid).put("vout", ours2.vout)).put(JSONObject().put("txid", pu2.getString("txid")).put("vout", pu2.getInt("vout")))
        val outs2 = JSONArray().put(JSONObject().put(rec[okIdx], 0.2)).put(JSONObject().put(chg[c9b], 0.29))
            .put(JSONObject().put(w(miner, "getnewaddress") as String, 0.2)).put(JSONObject().put(w(miner, "getnewaddress") as String, btc(peer2 - 20_000_000 - 10_000)))
        val q1 = (w(signer, "walletprocesspsbt", rpc.call("createpsbt", ins2, outs2, 0, true)) as JSONObject).getString("psbt")
        val q2 = (w(miner, "walletprocesspsbt", q1) as JSONObject).getString("psbt")
        rpc.call("sendrawtransaction", (rpc.call("finalizepsbt", q2) as JSONObject).getString("hex")); mine()
        check("S6b round ok", "rec $okIdx + chg $c9b funded")
        val mixedCoin = coinAt(rec[okIdx]); send(mixedCoin, ext, mixedCoin.sats - 500, null, 500); mine()
        check("S6c mixed output spent", "rec $okIdx used (only in our own transaction)")

        // S7: a consolidation made by another app on the same seed (only change: listtransactions never lists it),
        // not noted as sent here; then spent away, so only its spender leads back to it.
        val c10 = nw.freshChange().first
        val coin8 = coinAt(chg[c8]); val s7 = send(coin8, chg[c10], coin8.sats - 500, null, 500); mine()
        check("S7a consolidation", "chg $c10 funded, chg $c8 used")
        val coin10 = coinAt(chg[c10]); send(coin10, ext, coin10.sats - 500, null, 500); mine()
        check("S7b consolidation spent", "chg $c10 used (found back through its spender)")
        println("S7 consolidation $s7")

        // S8: a payment seen pending, then dropped from the mempool (node restarted without it), then abandoned.
        val yIdx = nw.receive().first
        val y = w(miner, "sendtoaddress", rec[yIdx], 0.25) as String
        check("S8a pending payment", "rec $yIdx used+funded (mempool)")
        rpc.call("stop"); Thread.sleep(4000)
        ProcessBuilder(bitcoind, "-datadir=$datadir", "-daemon", "-persistmempool=0", "-walletbroadcast=0").inheritIO().start().waitFor()
        for (k in 0 until 60) { if (runCatching { rpc.call("getblockcount") }.isSuccess && runCatching { w(nw.name, "getwalletinfo") }.isSuccess) break; Thread.sleep(1000) }
        assertTrue("dropped from the mempool", runCatching { rpc.call("getmempoolentry", y) }.isFailure)
        check("S8b dropped", "rec $yIdx NOT used")
        w(nw.name, "abandontransaction", y)
        check("S8c abandoned", "rec $yIdx NOT used")

        // S9: the same account restored from scratch (a fresh node wallet looking back from the start).
        val before = nw.utxos().map { it.outpoint to it.value }.toSet(); val balBefore = nw.balance()
        val (rb, cb) = nw.book()
        rpc.call("unloadwallet", nw.name)
        File(datadir, "regtest/wallets/${nw.name}").deleteRecursively()
        val dir2 = Files.createTempDirectory("kw-used-e2e-restored").toFile()
        nw = NodeWallet(dir2, rpc, NodeWallet.toVersion(tpub, 0x0488B21E), ScriptType.P2WPKH)
        nw.ensure(0)
        assertEquals("S9: same coins", before, nw.utxos().map { it.outpoint to it.value }.toSet())
        assertEquals("S9: same balance", balBefore, nw.balance())
        val (ra, ca) = nw.book()
        assertEquals("S9: same used receive", rb.used, ra.used); assertEquals("S9: same used change", cb.used, ca.used)
        lastNext = -1
        check("S9 restored", "same coins, balance and labels")

        // Leave the node as it was found (broadcasting, persisting its mempool).
        rpc.call("stop"); Thread.sleep(4000)
        ProcessBuilder(bitcoind, "-datadir=$datadir", "-daemon").inheritIO().start().waitFor()
        for (k in 0 until 60) { if (runCatching { rpc.call("getblockcount") }.isSuccess) break; Thread.sleep(1000) }
        println("\nSCENARIOS\n" + rows.joinToString("\n"))
        File(System.getProperty("java.io.tmpdir"), "kw-used-e2e-rows.txt").writeText(rows.joinToString("\n"))
    }
}
