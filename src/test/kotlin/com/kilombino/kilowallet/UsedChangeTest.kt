package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.crypto.Hashes.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An address counts as used only when a transaction that stands paid it, as an Electrum wallet sees it, read from
 * the wallet's own transactions too: the node's wallet lists neither change nor outputs of ours in a transaction we fund.
 */
class UsedChangeTest {
    /** Distinct P2WPKH-shaped scripts: change #0–#9, receive #0–#9 (n + 50), and one that is not ours. */
    private fun spk(n: Int) = byteArrayOf(0x00, 0x14) + ByteArray(20) { (n * 31 + it).toByte() }
    private val paths = (0 until 10).associate { spk(it).toHex() to (1 to it) } + (0 until 10).associate { spk(it + 50).toHex() to (0 to it) }
    private val external = spk(99)
    private fun rec(i: Int) = spk(i + 50)

    /** A raw legacy-format transaction: inputs (txid, vout) and outputs (value, script). */
    private fun raw(ins: List<Pair<String, Int>>, outs: List<Pair<Long, ByteArray>>): String {
        val b = java.io.ByteArrayOutputStream()
        fun le(v: Long, n: Int) { for (i in 0 until n) b.write(((v ushr (8 * i)) and 0xff).toInt()) }
        le(2, 4)
        b.write(ins.size)
        for ((txid, vout) in ins) { b.write(com.kilombino.pyblockwatch.crypto.Hashes.hexToBytes(txid).reversedArray()); le(vout.toLong(), 4); b.write(0); le(0xfffffffdL, 4) }
        b.write(outs.size)
        for ((v, s) in outs) { le(v, 8); b.write(s.size); b.write(s) }
        le(0, 4)
        return b.toByteArray().toHex()
    }
    private fun id(c: Char) = c.toString().repeat(64)
    private fun tx(hex: String, conf: Int) = NodeWallet.ownTx(hex, conf, paths)!!

    @Test fun onlyStandingTransactionsAndChangeOnlyOnesFoundBack() {
        val foreign = id('f')
        val txs = mapOf(
            // A confirmed send: an external payment and change #0. Spends a coin the wallet does not know (a coinjoin peer's).
            id('a') to tx(raw(listOf(foreign to 0), listOf(5_000L to external, 4_000L to spk(0))), 10),
            // A round another member double-spent: conflicted, paid change #1 only on paper.
            id('b') to tx(raw(listOf(id('a') to 1), listOf(1_000L to external, 2_000L to spk(1))), -2),
            // Pending but dropped from the mempool (or abandoned): change #2 was never paid.
            id('c') to tx(raw(listOf(id('a') to 1), listOf(1_000L to external, 2_000L to spk(2))), 0),
            // Pending and in the mempool: change #3 is paid, as an Electrum server shows it.
            id('d') to tx(raw(listOf(id('a') to 1), listOf(1_000L to external, 2_900L to spk(3))), 0),
            // A consolidation made by another app on the same seed: only change, so listtransactions never lists it.
            id('e') to tx(raw(listOf(id('a') to 1), listOf(3_800L to spk(4))), 8),
            // A later send spending it: listed, and it leads back to the consolidation.
            id('g') to tx(raw(listOf(id('e') to 0), listOf(3_500L to external)), 3),
            // A coinjoin round of ours: the mixed output to our own receive #4 (never a "receive" in listtransactions).
            id('h') to tx(raw(listOf(id('a') to 0, foreign to 1), listOf(2_000L to rec(4), 2_000L to external, 900L to spk(5))), 2),
            // A round that failed after broadcast (another member double-spent): receive #6 and change #6 only shown.
            id('i') to tx(raw(listOf(id('a') to 0, foreign to 2), listOf(2_000L to rec(6), 2_000L to external, 900L to spk(6))), -1),
        )
        val asked = mutableListOf<Pair<String, Boolean>>()
        val start = listOf(id('a'), id('b'), id('c'), id('d'), id('g'), id('h'), id('i'))
        val used = NodeWallet.paidIndexes(start, true, { it == id('d') }) { txid, listed -> asked += txid to listed; txs[txid] }
        assertEquals(setOf(1 to 0, 1 to 3, 1 to 4, 0 to 4, 1 to 5), used)
        // The consolidation was reached through an input, not listed; the peer's transaction was asked once and is not ours.
        assertTrue(id('e') to false in asked)
        assertEquals(1, asked.count { it.first == foreign })
        // To hand addresses out, every transaction the wallet knows counts: a failed round still showed its outputs.
        val shown = NodeWallet.paidIndexes(start, false, { it == id('d') }) { txid, _ -> txs[txid] }
        assertEquals(used + setOf(1 to 1, 1 to 2, 0 to 6, 1 to 6), shown)
    }

    @Test fun nothingListedNothingUsed() {
        assertEquals(emptySet(), NodeWallet.paidIndexes(emptyList(), true, { false }) { _, _ -> null })
    }
}
