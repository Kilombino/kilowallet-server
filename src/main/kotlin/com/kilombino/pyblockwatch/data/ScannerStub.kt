package com.kilombino.pyblockwatch.data

import com.kilombino.pyblockwatch.crypto.ScriptType
import com.kilombino.pyblockwatch.crypto.TxParse

/*
 * The few names of the app's Scanner.kt that its JamLedger (the 🫙 JAM wallet's coins and maker
 * earnings, shared as is) is written against. The app's Scanner walks addresses over Electrum;
 * this server reads the JoinMarket wallet from its own node by RPC (JamWallet.kt), so only these
 * plain types are needed here. Copied from the app's Scanner.kt, unchanged.
 */

/** One derived address and what the chain says about it. */
data class AddressRow(
    val chainIndex: Int,       // 0 = receive, 1 = change
    val index: Int,
    val address: String,
    val path: String,          // e.g. "m/0/3", shown so the user can follow along
    val scriptHash: String,
    val confirmed: Long = 0,
    val unconfirmed: Long = 0,
    val txCount: Int = 0,
    /** Set for an address of the hot wallet's second account (Taproot); null = the wallet's own type. */
    val type: ScriptType? = null,
    /** A JoinMarket wallet's jar (mixdepth 0–4); null for every other wallet. */
    val jar: Int? = null,
) {
    val total: Long get() = confirmed + unconfirmed
    val isUsed: Boolean get() = txCount > 0 || total > 0
}

/** A wallet transaction: its confirmations and, when known, what it did to this wallet (+ in, − out incl. fee). */
data class TxConf(val txid: String, val confirmations: Int, val pending: Boolean, val amount: Long? = null,
                  val spv: Boolean? = null,
                  /** The miners' fee, known when every input is this wallet's (null: a foreign input, a coinbase, not looked up). */
                  val fee: Long? = null)

object Scanner {
    fun isCoinbase(tx: TxParse.Tx): Boolean = tx.inputs.size == 1 && tx.inputs[0].txid.all { it == '0' } && tx.inputs[0].vout == -1
}
