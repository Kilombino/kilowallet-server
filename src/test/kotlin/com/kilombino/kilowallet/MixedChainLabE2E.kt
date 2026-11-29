package com.kilombino.kilowallet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Coins mixed by OTHER peers, seen by this server only through the chain: a Kilojoin v6 round made
 * in the regtest lab (/mnt/datos2/kj-lab, `kj-lab smoke`), whose outputs a fresh watch-only node
 * wallet of this test then holds. [Coinjoin.mixedOnChain] must call the round's equal outputs mixed
 * and its change not, and keep the answer in coinjoin.json ("mixed_chain").
 * Run with KW_KJLAB_RPC=http://127.0.0.1:19443 KW_KJLAB_TXID=<the round's txid>.
 */
class MixedChainLabE2E {
    private val url = System.getenv("KW_KJLAB_RPC")
    private val txid = System.getenv("KW_KJLAB_TXID")

    @Test fun roundByOtherPeersIsMixedOnChain() {
        assumeTrue("set KW_KJLAB_RPC and KW_KJLAB_TXID (regtest lab only)", url != null && txid != null)
        val rpc = Rpc(url!!, "kjlab", "kjlab", null)
        // The round's outputs, from the UTXO set.
        val outs = (0 until 12).mapNotNull { v ->
            (rpc.call("gettxout", txid, v, true) as? JSONObject)?.let { o -> Triple(v, Math.round(o.getDouble("value") * 1e8), o.getJSONObject("scriptPubKey").getString("address")) }
        }
        val amounts = outs.groupingBy { it.second }.eachCount()
        val mixed = outs.filter { amounts[it.second]!! >= 2 && it.second % 1000 == 0L }
        val change = outs.filter { it !in mixed }
        assertTrue("the round has equal outputs", mixed.size >= 2)
        val wallet = "kw-e2e-mixed-" + System.currentTimeMillis()
        rpc.call("createwallet", wallet, true, true, "", false, true)
        try {
            val picks = listOf(mixed.first(), change.firstOrNull()).filterNotNull()
            val descs = JSONArray(picks.map { (_, _, a) ->
                val d = (rpc.call("getdescriptorinfo", "addr($a)") as JSONObject).getString("descriptor")
                JSONObject().put("desc", d).put("timestamp", 0)
            })
            rpc.call("importdescriptors", descs, wallet = wallet, timeoutMs = 600_000)
            val dir = Files.createTempDirectory("kw-mixed").toFile()
            val cj = Coinjoin(dir, rpc) { emptyList() }
            assertTrue("an equal output of the round is mixed", cj.mixedOnChain(txid, mixed.first().first, wallet))
            change.firstOrNull()?.let { assertFalse("the change is not", cj.mixedOnChain(txid, it.first, wallet)) }
            // Kept: a new Coinjoin over the same folder answers without asking the node.
            val kept = JSONObject(java.io.File(dir, "coinjoin.json").readText()).getJSONObject("mixed_chain")
            assertEquals(true, kept.getBoolean("$txid:${mixed.first().first}"))
            println("round $txid: ${mixed.size} mixed outputs of ${mixed.first().second} sats, ${change.size} change; mixed_chain=$kept")
        } finally {
            runCatching { rpc.call("unloadwallet", wallet) }
        }
    }
}
