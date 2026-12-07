package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.data.JoinMarket
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 🫙 JAM: the node wallet's name, the bond alerts (each once per bond coin) and their texts, as the app's. */
class JamWalletTest {
    // A JoinMarket regtest wallet's export (the lab's maker1) with its fidelity bond for January 2027.
    private val text = "kilowallet-jm:v1:{\"n\":\"regtest\",\"x\":[\"tpubDDhUsEQBdTfPCBFiX4a3yoKepWmnmQGbdKTB7HPRy2fy7V2ipQi6aaLHTzFFQHu3PJQczwyBENSDuBRzJ5qFQG83q4B8RvY1AEHvEGnrdYU\",\"tpubDDhUsEQBdTfPEEjre9n2sZLeXaDwFmsvba874RhvB2HSZKtVZP52P8BiJ6kfzExVAyNN5bnQdPRcnoEgnpzt7HUiieH2he2wucrW7tHfTUq\",\"tpubDDhUsEQBdTfPFJhgrgbxRFNjnqU5mUnMzY3w1HbG27h7dJgi6qk8zFTCq6pFYeUT6aYF858D6H47j9Gm9c5BKwAfzrHpeZJ45G4cJkExwcj\",\"tpubDDhUsEQBdTfPJCuPjH5vwamVUPdxbtrvPKnB7YrWhebBP1A5FCutriR4igd1eo8yZtep2gV4ZQ2azJqUp5Noo93wQL4Tc3qMB8mZ4fZ2M8P\",\"tpubDDhUsEQBdTfPLtRksXt3nCQ1HkBaFewiLEaUYPruVDEvbzbjLGpogXKvFiGDeSRZndTxS4qcMZNURxVwXEWV9nCuyv6zPWwtSSCxJrcZ6h7\"],\"b\":[[84,1798761600]]}"
    private val rpc = Rpc("http://127.0.0.1:1/", "x", "x", null)

    private fun wallet(dir: File, t: String = text) = JamWallet(dir, rpc, JoinMarket.parse(t, allowTestNetworks = true))

    @Test fun nameFollowsTheWholeSet() {
        val dir = Files.createTempDirectory("jam").toFile()
        val a = wallet(dir)
        assertTrue(a.name.startsWith("kilowallet-jm-") && a.name.length == "kilowallet-jm-".length + 10)
        assertEquals(a.name, wallet(dir).name)
        // A new bond in the export: a new node wallet (as the app's JamWatch.rpcNode).
        val more = text.replace("\"b\":[", "\"b\":[[83," + JoinMarket.lockTime(83) + "],")
        assertTrue(wallet(dir, more).name != a.name)
        // The bond's address is JoinMarket's own (the lab's fidelity_bonds json).
        assertEquals("bcrt1qnrm90h5cuk6jz3mx6pnvfn4q26pgn47nprwfgm7fxver9usmzays5f40d0", a.bonds.single().address)
    }

    @Test fun alertsOncePerBondCoin() {
        val dir = Files.createTempDirectory("jam").toFile()
        val w = wallet(dir)
        val s = w.bonds.single()
        val lock = s.bond.locktime
        val confirmed = lock - 365L * 86_400
        fun st(txid: String) = JoinMarket.BondState(s, value = 50_000_000, txid = "$txid:0", height = 10, confirmationTime = confirmed, everUsed = true)
        val got = mutableListOf<Pair<String, String>>()
        val add: (String, String) -> Unit = { t, x -> got += t to x }
        // 8 days before: nothing yet; 3 days before: "unlocks in 3 days", once.
        assertEquals(0, w.alerts(listOf(st("aa")), lock - 8 * 86_400, add).size)
        assertEquals(1, w.alerts(listOf(st("aa")), lock - 3 * 86_400 + 60, add).size)
        assertEquals("Fidelity bond unlocks in 3 days", got.last().first)
        assertTrue(got.last().second.startsWith("50 000 000 sats locked until 2027-01-01"), got.last().second)
        assertEquals(0, w.alerts(listOf(st("aa")), lock - 2 * 86_400, add).size)
        // Unlocked, then worth nothing (as long after the locktime as it was locked before).
        w.alerts(listOf(st("aa")), lock + 60, add)
        assertEquals("Fidelity bond unlocked", got.last().first)
        w.alerts(listOf(st("aa")), lock + 366L * 86_400, add)
        assertEquals("Fidelity bond no longer counts", got.last().first)
        // Remembered on disk: a restart does not tell again; a renewed bond (a new coin) is told about again.
        assertEquals(0, wallet(dir).alerts(listOf(st("aa")), lock + 60, add).size)
        assertEquals(1, wallet(dir).alerts(listOf(st("bb")), lock + 60, add).size)
        assertTrue(JSONObject(File(dir, "jam-state.json").readText()).getJSONArray("alerted").length() >= 4)
    }

    @Test fun tomorrow() {
        assertEquals("Fidelity bond unlocks tomorrow", JamWallet.alertText(JoinMarket.Alert.UNLOCKS_SOON, 1, 1_000_000L, 1_000_000L - 3600).first)
    }
}
