package com.kilombino.kilowallet

import java.io.File

/**
 * Kilowallet for a home node: the app's wallet, reading the chain from the node itself (no
 * Electrum server). Configuration from the environment, filled in by the StartOS package:
 *   KILOWALLET_DATA    data directory (default /data)
 *   KILOWALLET_PORT    web port (default 8080)
 *   BITCOIN_RPC_URL    e.g. http://bitcoind.startos:8332/
 *   BITCOIN_RPC_USER / BITCOIN_RPC_PASS, or BITCOIN_RPC_COOKIE (path to .cookie)
 *   KILOWALLET_ARKD    the Ark engine binary (default /opt/kilowallet/kilombino-arkd)
 *   KILOWALLET_NETWORK coinjoin network name (default blake2b; tests use another, so their
 *                      pools never list on mainnet)
 *   KILOWALLET_RELAY   tests only, with a test KILOWALLET_NETWORK: a local relay (plain ws:// on the loopback)
 *   KILOWALLET_TOR_SOCKS  host:port of a SOCKS5 proxy into Tor (Umbrel's or StartOS's): PAY THROUGH
 *                      JOINBLAKET reaches its directory, an onion, through it. Unset or empty: no
 *                      JoinBlaket (the page says Tor is not available)
 *                      ROBLO (the Roblosats client) goes through the same proxy; without it, ROBLO reaches nothing
 *   KILOWALLET_ROBLO_LAB_ZIP  tests only, with a test KILOWALLET_NETWORK: a regtest lab's Roblosats client
 *                      (its coordinator on this machine); the client then reaches nothing but the lab
 *   KILOWALLET_JB_DIRECTORY / KILOWALLET_JB_DIRECTORY_ID  tests only, with a test KILOWALLET_NETWORK:
 *                      a regtest JoinMarket lab's directory (host:port) and its nick-auth id
 *
 * On mainnet (KILOWALLET_NETWORK blake2b) the server first checks that the node follows the
 * BLAKE2b chain ([ChainCheck]) and refuses to work with one on the SHA-256 chain.
 */
fun main() {
    val env = System.getenv()
    env["KILOWALLET_NETWORK"]?.let { com.kilombino.pyblockwatch.coinjoin.Protocol.NETWORK = it; NodeWallet.testnet = it != "blake2b" }
    // A test may use a relay of its own, so a test pool never reaches relay.kilombino.com at all.
    // Only with a test network: a real node always uses the real relay.
    env["KILOWALLET_RELAY"]?.let { r ->
        require(com.kilombino.pyblockwatch.coinjoin.Protocol.NETWORK != "blake2b") { "KILOWALLET_RELAY needs a test KILOWALLET_NETWORK" }
        com.kilombino.pyblockwatch.coinjoin.Protocol.RELAY = r
    }
    val dir = File(env["KILOWALLET_DATA"] ?: "/data").apply { mkdirs() }
    val rpc = Rpc(env["BITCOIN_RPC_URL"] ?: "http://127.0.0.1:8332/", env["BITCOIN_RPC_USER"], env["BITCOIN_RPC_PASS"], env["BITCOIN_RPC_COOKIE"])
    val port = (env["KILOWALLET_PORT"] ?: "8080").toInt()
    // A SOCKS address like "10.21.21.11:9050"; Umbrel's compose leaves ":" when it has no Tor proxy to give.
    val socks = env["KILOWALLET_TOR_SOCKS"]?.trim()?.takeIf { s -> s.substringBeforeLast(':', "").isNotBlank() && s.substringAfterLast(':').toIntOrNull() != null }
    val jbDirectory = env["KILOWALLET_JB_DIRECTORY"]?.trim()?.ifEmpty { null }?.let { d ->
        require(com.kilombino.pyblockwatch.coinjoin.Protocol.NETWORK != "blake2b") { "KILOWALLET_JB_DIRECTORY needs a test KILOWALLET_NETWORK" }
        Triple(d.substringBeforeLast(':'), d.substringAfterLast(':').toInt(), env["KILOWALLET_JB_DIRECTORY_ID"] ?: d)
    }
    // Kilojoin relays by .onion (the community's Kilojoin Relays) through the same Tor proxy; without one they are skipped.
    socks?.let { sa -> com.kilombino.pyblockwatch.coinjoin.RelayClient.torProxy = {
        java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress(sa.substringBeforeLast(':'), sa.substringAfterLast(':').toInt()))
    } }
    val joinblaket = JoinBlaket(dir, rpc, socks, jbDirectory)
    System.err.println(if (socks != null) "JoinBlaket: Tor through $socks" else "JoinBlaket: no Tor proxy (KILOWALLET_TOR_SOCKS unset): PAY THROUGH JOINBLAKET is off")
    val robloLab = env["KILOWALLET_ROBLO_LAB_ZIP"]?.trim()?.ifEmpty { null }?.let { z ->
        require(com.kilombino.pyblockwatch.coinjoin.Protocol.NETWORK != "blake2b") { "KILOWALLET_ROBLO_LAB_ZIP needs a test KILOWALLET_NETWORK" }
        File(z).also { require(it.isFile) { "no file $z" } }
    }
    val version = Web::class.java.`package`?.implementationVersion ?: Web.VERSION
    val roblo = Roblo(dir, socks, robloLab) { version }
    if (robloLab != null) System.err.println("ROBLO: LAB client $robloLab (reaches the lab only)")
    val web = Web(dir, rpc, port, Web.ArkRpc(env["BITCOIN_RPC_URL"], env["BITCOIN_RPC_USER"], env["BITCOIN_RPC_PASS"], env["BITCOIN_RPC_COOKIE"]), joinblaket, roblo)
    web.coinjoin.onEvent = { e -> System.err.println("EVENT ${e.title}: ${e.text}") }
    web.start()
    System.err.println("Kilowallet listening on $port, node ${env["BITCOIN_RPC_URL"] ?: "http://127.0.0.1:8332/"}")
}
