package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.crypto.Address
import com.kilombino.pyblockwatch.crypto.Hashes.toHex
import com.kilombino.pyblockwatch.crypto.ScriptType
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** A receive address counts as used only when a payment that stands reached it, as an Electrum wallet sees it. */
class UsedReceiveTest {
    private val keys = (0 until 6).map { i -> ByteArray(33) { if (it == 0) 2 else (i * 7 + it).toByte() } }
    private val index = keys.withIndex().associate { (i, k) -> Address.scriptPubKey(k, ScriptType.P2WPKH).toHex() to i }
    private fun e(i: Int, conf: Int, cat: String = "receive", txid: String = "t$i", abandoned: Boolean = false) =
        JSONObject().put("category", cat).put("address", Address.encode(keys[i], ScriptType.P2WPKH))
            .put("confirmations", conf).put("txid", txid).put("abandoned", abandoned)

    @Test fun onlyPaymentsThatStand() {
        val entries = JSONArray(listOf(
            e(0, 12),                        // confirmed
            e(1, -3),                        // conflicted: a round another member double-spent
            e(2, 0, txid = "inpool"),        // pending, in the mempool
            e(3, 0, txid = "dropped"),       // pending, dropped from the mempool
            e(4, 0, abandoned = true),       // abandoned
            e(5, 101, cat = "send"),         // not a receive
        ))
        val used = NodeWallet.receivedIndexes(entries, index) { it == "inpool" }
        assertEquals(setOf(0, 2), used)
        // To hand addresses out, anything a broadcast transaction showed stays used.
        assertEquals(setOf(0, 1, 2, 3, 4), NodeWallet.receivedIndexes(entries, index, onlyStanding = false) { it == "inpool" })
    }
}
