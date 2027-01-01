package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.roblo.RobloBridge
import com.kilombino.pyblockwatch.roblo.RobloStore
import com.kilombino.pyblockwatch.roblo.RobloWallet
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** ROBLO on the server: the bridge's answers as events, the store sealed on disk, the closed list of calls, the client's files. */
class RobloTest {
    private val dir = Files.createTempDirectory("kw-roblo").toFile()
    private val key = Vault.newRobloKey()
    private val uuid = "123e4567-e89b-42d3-a456-426614174000"

    @After fun clean() { RobloWallet.request.value = null; dir.deleteRecursively() }

    private fun roblo() = Roblo(dir, null) { "0.12.0" }

    @Test fun theBridgesCallsComeBackAsFunctionAndArguments() {
        val tricky = listOf("plain", "it's \"quoted\"\nline\ttab \\ back", "</script><b>&amp;", "€ 丰 🤖", "", " ")
        for (a in tricky) for (b in tricky) {
            val js = "window.AndroidRobosats && window.AndroidRobosats.onResolvePromise('${RobloBridge.encodeForJavaScript(a)}', '${RobloBridge.encodeForJavaScript(b)}')"
            assertEquals("onResolvePromise" to listOf(a, b), Roblo.parseCall(js))
        }
        assertEquals("onWsClose" to listOf("ws://x.onion/relay/"), Roblo.parseCall("window.AndroidRobosats && window.AndroidRobosats.onWsClose('ws://x.onion/relay/')"))
        // only the page's callbacks, only in that shape
        assertNull(Roblo.parseCall("window.AndroidRobosats && window.AndroidRobosats.eval('1')"))
        assertNull(Roblo.parseCall("alert(1)"))
        assertNull(Roblo.parseCall("window.AndroidRobosats && window.AndroidRobosats.onResolvePromise('a', b)"))
        assertNull(Roblo.parseCall("window.AndroidRobosats && window.AndroidRobosats.onResolvePromise('unterminated)"))
    }

    @Test fun theStoreIsSealedOnDiskOwnerOnlyAndGoneWhenLocked() {
        val r = roblo()
        r.unlocked(key)
        val page = r.open(listOf("walletPay", "walletAddress")) { "" }
        val token = "robot-token-SECRET-1234567890"
        assertTrue(r.call(page, call("setEncryptedStorage", uuid, "garage_slots", """{"a":{"token":"$token"}}""")))
        val ev = r.poll(page, 3000)
        assertEquals("onResolvePromise", ev.getJSONObject(0).getString("fn"))
        val f = File(dir, "roblo/store.json")
        assertTrue(f.isFile)
        assertFalse("the token is not in the file in clear", f.readText().contains(token))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.parentFile.toPath())))
        // read back by the page
        assertTrue(r.call(page, call("getEncryptedStorage", uuid, "garage_slots")))
        assertTrue(r.poll(page, 3000).getJSONObject(0).getJSONArray("args").getString(1).contains(token))
        // locked: the page is closed and nothing can be read
        r.locked()
        assertFalse(r.isOpen)
        try { r.call(page, call("getEncryptedStorage", uuid, "garage_slots")); fail() } catch (e: Roblo.Closed) {}
        try { r.open(emptyList()) { "" }; fail() } catch (e: IllegalStateException) {}
        // the same key opens it again; another key reads nothing
        Roblo(dir, null).apply { unlocked(Vault.newRobloKey()); val p = open(emptyList()) { "" }; call(p, call("getEncryptedStorage", uuid, "garage_slots"))
            assertEquals("", poll(p, 3000).getJSONObject(0).getJSONArray("args").getString(1)) }
        Roblo(dir, null).apply { unlocked(key); val p = open(emptyList()) { "" }; call(p, call("getEncryptedStorage", uuid, "garage_slots"))
            assertTrue(poll(p, 3000).getJSONObject(0).getJSONArray("args").getString(1).contains(token)) }
    }

    @Test fun onlyTheBridgesMethodsAndOnlyTheOfferedWalletFunctions() {
        val r = roblo(); r.unlocked(key)
        val page = r.open(listOf("walletAddress")) { "" }
        assertFalse(r.call(page, call("evaluate", uuid, "x")))
        assertFalse(r.call(page, call("walletPayInvoice", uuid, "lnbc1", "kilobot/1")))
        assertFalse(r.call(page, call("walletInvoice", uuid, 1000, "memo")))
        assertFalse("not offered to this wallet", r.call(page, call("walletPay", uuid, "bc1qxyz0000000000000000000000000000", 1000, "kilobot/1", 2.0)))
        assertNull(RobloWallet.request.value)
        assertTrue(r.call(page, call("walletAddress", uuid, "payout", "kilobot/24")))
        val req = RobloWallet.request.value as RobloWallet.Request.Address
        assertEquals("payout", req.purpose)
        // the wallet page is told a sheet is waiting
        assertEquals("wallet", r.poll(page, 3000).getJSONObject(0).getString("t"))
        RobloWallet.finish(req, true, "bc1qanswer")
        val ans = r.poll(page, 3000).getJSONObject(0)
        assertEquals(listOf(uuid, "bc1qanswer"), ans.getJSONArray("args").toList())
    }

    /** 0.16.5: the client's WebSocket protocol since Roblosats 0.9.19: sendWsMessage(id, message) and closeWS(id). */
    @Test fun webSocketCallsByConnectionId() {
        val r = roblo(); r.unlocked(key)
        val page = r.open(listOf()) { "" }
        // a send on an id with no socket tells the page that connection closed, under its id
        assertTrue(r.call(page, call("sendWsMessage", uuid, "[\"REQ\"]")))
        val ev = r.poll(page, 3000).getJSONObject(0)
        assertEquals("onWsClose", ev.getString("fn")); assertEquals(listOf(uuid), ev.getJSONArray("args").toList())
        assertTrue(r.call(page, call("closeWS", uuid)))
        val html = String(r.index(r.info(listOf()), ""))
        assertTrue(html.contains("A.sendWsMessage=function(id,m){q('sendWsMessage',[id,m]);return true;};"))
        assertTrue(html.contains("'closeWS'"))
    }

    @Test fun noClearnetAndNoAddressOfThisNetwork() {
        val r = roblo(); r.unlocked(key)
        val page = r.open(emptyList()) { "" }
        r.call(page, call("setEncryptedStorage", uuid, RobloStore.CLEARNET, "true"))
        r.poll(page, 3000)
        r.call(page, call("getEncryptedStorage", uuid, RobloStore.CLEARNET))
        assertEquals("false", r.poll(page, 3000).getJSONObject(0).getJSONArray("args").getString(1))
        for (u in listOf("http://127.0.0.1:8332/", "http://192.168.1.10/api/tx", "http://localhost/", "http://[::1]/", "http://10.21.21.8:3000/")) {
            assertTrue(r.call(page, call("sendText", uuid, "GET", u, "", "")))
            val e = r.poll(page, 3000).getJSONObject(0)
            assertEquals(u, "onRejectPromise", e.getString("fn"))
        }
        assertFalse(JSONObject(r.info(emptyList()).toString()).getBoolean("clearnet"))
    }

    @Test fun aSecondPageClosesTheFirst() {
        val r = roblo(); r.unlocked(key)
        val a = r.open(emptyList()) { "" }
        val b = r.open(emptyList()) { "" }
        try { r.poll(a, 10); fail() } catch (e: Roblo.Closed) {}
        assertEquals(0, r.poll(b, 10).length())
    }

    @Test fun theClientsFilesAndItsPage() {
        val r = roblo()
        for (bad in listOf("", "../x", "static/../index.html", "static//a", "./LICENSE", "static/frontend/nope.js")) assertNull(bad, r.asset(bad))
        assertNull("index.html only with the shim", r.asset("index.html"))
        val js = r.asset("static/css/fonts.css")
        assertNotNull(js); assertTrue(js!!.second.startsWith("text/css"))
        val html = String(r.index(r.info(listOf("walletPay")), "https://mempool.kilombino.com"))
        val head = html.indexOf("<head>")
        assertTrue(html.substring(head, head + 40).contains("<script>(function(){"))
        assertTrue(html.indexOf("AndroidAppRobosats") < html.indexOf("static/frontend/main"))
        assertTrue(Roblo.CSP.contains("sandbox allow-scripts") && !Roblo.CSP.contains("allow-same-origin"))
        assertTrue(Roblo.CSP.contains("frame-ancestors 'self'"))
        assertTrue(r.clientTag.startsWith("v0.9."))
    }

    @Test fun theVaultKeepsTheRobloKeyAndAnOldVaultHasNone() {
        val v = Vault(dir)
        v.store(listOf("abandon", "about"), "", "password1")
        assertNull(v.open("password1").robloKey)
        v.store(listOf("abandon", "about"), "", "password1", key)
        assertEquals(key, v.open("password1").robloKey)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, "vault.json").toPath())))
    }

    private fun call(m: String, vararg a: Any) = JSONObject().put("m", m).put("a", JSONArray(a.toList()))
    private fun JSONArray.toList(): List<String> = (0 until length()).map { getString(it) }
}
