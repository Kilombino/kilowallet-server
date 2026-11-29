package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.coinjoin.Protocol
import com.kilombino.pyblockwatch.crypto.TxParse

/**
 * A coin that came out of a Kilojoin round this server did not take part in (the round was made
 * by the phone, another device, or before a restore) is recognised from the transaction that made
 * it, as the app does (MixedCoins.looksMixed in Kilowallet, kept identical).
 */
object MixedChain {
    /**
     * True when output [vout] of [rawHex] is one of a Kilojoin round's mixed outputs: two or more
     * outputs of its exact (round) amount, two or more inputs, at most one change per input, the
     * same output type for all, and every input signed with the unified sighash 0x21 of Kilojoin.
     */
    fun looksMixed(rawHex: String, vout: Int): Boolean = runCatching {
        val tx = TxParse.parse(rawHex)
        val mine = tx.outputs.getOrNull(vout) ?: return false
        val v = mine.value
        if (v < Protocol.TEST_MIN_AMOUNT || v % 1000 != 0L) return false
        val equal = tx.outputs.count { it.value == v }
        if (equal < 2 || tx.inputs.size < 2 || tx.outputs.size - equal > tx.inputs.size) return false
        if (tx.outputs.any { it.scriptPubKey.size != mine.scriptPubKey.size || it.scriptPubKey[0] != mine.scriptPubKey[0] }) return false
        tx.inputs.all { i -> i.witness.isNotEmpty() && i.witness[0].size >= 64 && (i.witness[0].last().toInt() and 0xFF) == 0x21 }
    }.getOrDefault(false)
}
