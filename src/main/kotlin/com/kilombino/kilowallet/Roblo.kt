package com.kilombino.kilowallet

import com.kilombino.pyblockwatch.roblo.RobloBridge
import com.kilombino.pyblockwatch.roblo.RobloNet
import com.kilombino.pyblockwatch.roblo.RobloStore
import com.kilombino.pyblockwatch.roblo.RobloWallet
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🤖 ROBLO on the server: the Roblosats client, as the app's ROBLO tab, shown by this server's web
 * page. The app's own bridge ([RobloBridge]: storage, every request and WebSocket over Tor with a
 * circuit per robot, the wallet requests) runs here; the page runs in the browser.
 *
 * How the page reaches the bridge (the app's WebView calls it in-process):
 * - The client is served at /roblo/ into an iframe that is SANDBOXED (CSP `sandbox`, no
 *   allow-same-origin): it has an origin of its own that is nobody's, so it can't read or call
 *   the wallet's API with the session cookie, nor touch the wallet's page. It has no network of
 *   its own either (connect-src: only this server's static files).
 * - Its window.AndroidAppRobosats ([shim]) posts each call to the wallet page (the parent), which
 *   passes it on to /api/roblo/call with the session. The bridge's answers (what the app runs in
 *   the WebView with evaluateJavascript) are queued as events ([events]) the wallet page fetches
 *   (/api/roblo/poll, a long poll) and posts into the iframe.
 *
 * What it keeps (robot tokens, the Garage Key, Roblosats' settings) is the client's encrypted
 * storage: a file of this server (roblo/store.json, mode 600), every value sealed with AES-GCM
 * under a key kept in the wallet's vault, so it opens only with the wallet's password and is
 * gone from memory once the wallet locks. Nothing of it is ever logged.
 *
 * Differences with the app: always through Tor (Clearnet mode is not offered: the node's network
 * stays out of reach and the coordinators never see its address); no Lightning node, so bonds and
 * escrows on Lightning are paid from another wallet (the client shows the invoice and its QR) and
 * the payout invoice is pasted; on-chain bonds and escrows are paid from this wallet; one page at a
 * time (opening it in another tab closes the first); no background notices.
 */
class Roblo(
    dir: File,
    /** host:port of the SOCKS proxy into Tor (KILOWALLET_TOR_SOCKS), or null: then ROBLO can't reach anything. */
    val torSocks: String?,
    /** A regtest lab's client zip (tests only, with a test network): the client then reaches nothing but the lab. */
    private val labZip: File? = null,
    private val version: () -> String = { "" },
) {
    private val folder = File(dir, "roblo")
    private val storeFile = File(folder, "store.json")
    private val rnd = SecureRandom()
    @Volatile private var store: RobloStore? = null
    @Volatile private var page: Page? = null

    val lab: Boolean get() = labZip != null

    init {
        if (labZip != null) {
            require(NodeWallet.testnet) { "a ROBLO lab client needs a test KILOWALLET_NETWORK" }
            RobloWallet.labRegtest = true
        }
    }

    // ------------------------------------------------------------------ the store

    /** The wallet unlocked: the store opens with [hexKey] (from the vault). */
    @Synchronized fun unlocked(hexKey: String) {
        if (store != null) return // already open (another unlock of the same wallet): the open page keeps its store
        val key = SecretKeySpec(hex(hexKey).also { require(it.size == 32) }, "AES")
        store = RobloStore(FileValues(storeFile), Sealer(key))
    }

    /** The wallet locked (or was forgotten): the page closes and the store's contents leave memory. */
    @Synchronized fun locked() {
        closePage("locked")
        store = null
    }

    /** The wallet is forgotten: its ROBLO store goes with it (its key was in the vault). */
    @Synchronized fun forget() {
        locked()
        folder.listFiles()?.forEach { it.delete() }
        folder.delete()
    }

    val isOpen: Boolean get() = store != null

    /** The client's values on disk: one JSON object, written whole (temp file, then moved), mode 600. */
    private class FileValues(private val f: File) : RobloStore.KeyValues {
        private val m: MutableMap<String, String> = LinkedHashMap()
        init {
            if (f.isFile) JSONObject(f.readText()).let { o -> o.keys().forEach { k -> m[k] = o.getString(k) } }
        }
        @Synchronized override fun get(key: String) = m[key]
        @Synchronized override fun put(key: String, value: String) { m[key] = value; save() }
        @Synchronized override fun remove(key: String) { if (m.remove(key) != null) save() }
        @Synchronized override fun keys(): Set<String> = m.keys.toSet()
        private fun save() {
            val dir = f.parentFile
            if (!dir.isDirectory) { dir.mkdirs(); private(dir, "rwx------") }
            val tmp = File(dir, f.name + ".tmp")
            Files.newOutputStream(tmp.toPath()).use { it.write(JSONObject(m as Map<*, *>).toString().toByteArray()) }
            private(tmp, "rw-------")
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        private fun private(f: File, perms: String) {
            runCatching { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString(perms)) }
                .onFailure { f.setReadable(false, false); f.setReadable(true, true); f.setWritable(false, false); f.setWritable(true, true) }
        }
    }

    /** AES-256-GCM, "1:" + base64(iv ‖ ciphertext+tag). */
    private class Sealer(private val key: SecretKeySpec) : RobloStore.Sealer {
        private val rnd = SecureRandom()
        override fun seal(plain: String): String? = runCatching {
            val iv = ByteArray(12).also { rnd.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            "1:" + Base64.getEncoder().encodeToString(iv + c.doFinal(plain.toByteArray(Charsets.UTF_8)))
        }.getOrNull()
        override fun open(sealed: String): String? = runCatching {
            require(sealed.startsWith("1:"))
            val b = Base64.getDecoder().decode(sealed.removePrefix("1:"))
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12)) }
            String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
        }.getOrNull()
    }

    // ------------------------------------------------------------------ the client's files

    private val assets: Map<String, ByteArray> by lazy {
        val zip = labZip?.readBytes() ?: (javaClass.getResourceAsStream("/roblo-client.zip")?.readBytes()
            ?: error("the Roblosats client is not in this build"))
        val m = HashMap<String, ByteArray>()
        ZipInputStream(zip.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) m[e.name] = z.readBytes()
            }
        }
        m
    }

    /** The pinned client ("v0.9.17-kw8"), or "lab". */
    val clientTag: String by lazy {
        if (labZip != null) "lab" else runCatching {
            javaClass.getResourceAsStream("/roblo-client.pin")!!.bufferedReader().readLines().first { it.startsWith("tag=") }.substringAfter('=')
        }.getOrDefault("?")
    }

    /** A file of the client for /roblo/[rel]: its bytes and type, or null when it isn't one. */
    fun asset(rel: String): Pair<ByteArray, String>? {
        if (rel.isEmpty() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        if (rel == "index.html") return null // served by index(), with the shim
        val b = assets[rel] ?: return null
        if (rel == "LICENSE" || rel == "SOURCE") return b to "text/plain; charset=utf-8"
        return b to (MIME[rel.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream")
    }

    /** The client's index.html with [shim] first in its head. */
    fun index(info: JSONObject, explorer: String): ByteArray {
        val html = String(assets.getValue("index.html"), Charsets.UTF_8)
        val tag = "<script>" + shim(info, explorer) + "</script>"
        val i = html.indexOf("<head>")
        return (if (i < 0) tag + html else html.substring(0, i + 6) + tag + html.substring(i + 6)).toByteArray()
    }

    /** What hostInfo says (client kw4): no Clearnet here, the wallet functions this wallet offers. */
    fun info(features: List<String>): JSONObject = JSONObject().put("host", "kilowallet").put("version", version())
        .put("clearnet", false).put("platform", "server").put("features", JSONArray(features))

    // ------------------------------------------------------------------ the page

    /** One open page: its bridge and the events waiting for it. */
    private inner class Page(val id: String, features: List<String>, explorer: () -> String) {
        val events = LinkedBlockingDeque<JSONObject>(MAX_EVENTS)
        val logs = ArrayDeque<String>()
        @Volatile var lastPoll = System.currentTimeMillis()
        @Volatile var features: List<String> = features
        val bridge: RobloBridge

        init {
            val s = store ?: error("locked")
            val host = object : RobloBridge.Host {
                override fun evaluate(js: String) { parseCall(js)?.let { push(JSONObject().put("t", "js").put("fn", it.first).put("args", JSONArray(it.second))) } }
                override fun copyToClipboard(text: String) { push(JSONObject().put("t", "copy").put("text", text)) }
                override fun share(text: String) { push(JSONObject().put("t", "copy").put("text", text)) }
                override fun keepScreenOn(on: Boolean) {}
                override fun reload() { push(JSONObject().put("t", "reload")) }
                override fun torStatus() = if (torUp()) "ON" else "OFF"
                override fun appVersion() = version()
                override fun recentLogs() = synchronized(logs) { logs.joinToString("\n") }
                override fun explorer() = explorer()
                override fun platform() = "server"
                override fun features() = this@Page.features
            }
            val net = RobloNet(torSocks = { socks() }, clearnet = { false }, allowLocal = false, clearnetHosts = { emptySet() }, labOnly = lab)
            bridge = RobloBridge(host, s, net)
        }

        fun push(e: JSONObject) {
            if (!events.offerLast(e)) { events.pollFirst(); events.offerLast(e) }
        }

        fun log(line: String) = synchronized(logs) {
            logs.addLast(java.time.LocalTime.now().withNano(0).toString() + " " + line)
            while (logs.size > 300) logs.removeFirst()
        }
    }

    /**
     * A new page (the ROBLO tab opened): any page before it closes, so one browser tab at a time
     * drives the bridge (the wallet requests are one at a time too). Returns its id.
     */
    @Synchronized fun open(features: List<String>, explorer: () -> String): String {
        check(store != null) { "locked" }
        closePage("another tab opened ROBLO")
        val id = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val p = Page(id, features, explorer)
        android.util.Log.sink = { line -> p.log(line) }
        page = p
        return id
    }

    private fun pageOf(id: String): Page = page?.takeIf { it.id == id } ?: throw Closed()

    class Closed : Exception("This ROBLO page was closed (the wallet locked, or ROBLO was opened in another tab): open it again.")

    @Synchronized private fun closePage(why: String) {
        val p = page ?: return
        page = null
        android.util.Log.sink = null
        runCatching { p.bridge.close() }
        p.push(JSONObject().put("t", "closed").put("why", why))
    }

    /** The wallet functions on offer changed (the wallet's mode): the open page's hostInfo follows. */
    fun setFeatures(f: List<String>) { page?.features = f }

    /**
     * The events for page [id], waiting up to [waitMs] for the first one. A page nobody polls for
     * [IDLE_MS] is closed (its connections too).
     */
    fun poll(id: String, waitMs: Long): JSONArray {
        val p = pageOf(id)
        p.lastPoll = System.currentTimeMillis()
        val out = JSONArray()
        val first = p.events.pollFirst(waitMs, TimeUnit.MILLISECONDS) ?: return out
        out.put(first)
        while (out.length() < 500) out.put(p.events.pollFirst() ?: break)
        p.lastPoll = System.currentTimeMillis()
        return out
    }

    /** Closes a page nobody has polled for a while (the browser tab went away). */
    fun sweep() {
        val p = page ?: return
        if (System.currentTimeMillis() - p.lastPoll > IDLE_MS) synchronized(this) { if (page === p) closePage("idle") }
    }

    /** A wallet request was queued by the bridge: the wallet page shows its sheet. */
    fun walletAsked(id: String) { pageOf(id).push(JSONObject().put("t", "wallet")) }

    /**
     * One call of the page ({m, a}), on the bridge: the closed list of [RobloBridge]'s methods, with
     * typed arguments; a wallet method only when this wallet offers it. Server rules on top: no
     * Clearnet, and the rescue explorer may not be an address of this machine or its network.
     * False when refused.
     */
    fun call(id: String, request: JSONObject): Boolean {
        val p = pageOf(id)
        val b = p.bridge
        val a = request.optJSONArray("a") ?: JSONArray()
        fun s(i: Int): String = if (i >= a.length() || a.isNull(i)) "" else a.get(i).toString()
        fun d(i: Int): Double = if (i >= a.length() || a.isNull(i)) Double.NaN else a.optDouble(i, Double.NaN)
        fun z(i: Int): Boolean = i < a.length() && a.optBoolean(i, false)
        val m = request.optString("m")
        if (m in RobloBridge.WALLET_FEATURES && m !in p.features) return false
        when (m) {
            "setNetworkMode" -> b.setNetworkMode(true, false, "")
            "generateRoboname" -> b.generateRoboname(s(0), s(1))
            "generateRobohash" -> b.generateRobohash(s(0), s(1))
            "copyToClipboard" -> b.copyToClipboard(s(0))
            "shareText" -> b.shareText(s(0))
            "keepScreenOn" -> b.keepScreenOn(z(0))
            "getTorStatus" -> b.getTorStatus(s(0))
            "getRecentLogs" -> b.getRecentLogs(s(0))
            "restart" -> b.restart()
            "getEncryptedStorage" -> b.getEncryptedStorage(s(0), s(1))
            "setEncryptedStorage" -> b.setEncryptedStorage(s(0), s(1), if (s(1).trim() == RobloStore.CLEARNET) "false" else s(2))
            "deleteEncryptedStorage" -> b.deleteEncryptedStorage(s(0), s(1))
            "sendRequest" -> b.sendRequest(s(0), s(1), s(2), s(3), s(4))
            "sendBinary" -> b.sendBinary(s(0), s(1), s(2), s(3))
            "getBinary" -> b.getBinary(s(0), s(1))
            "sendText" -> {
                val host = runCatching { java.net.URI(s(2).trim()).host?.lowercase()?.trim('[', ']') }.getOrNull()
                if (host == null || RobloNet.isLocal(host)) { rejectNow(p, s(0), "Addresses of this server or its network are not reachable from Roblosats: use an explorer on the internet or an onion.") ; return true }
                b.sendText(s(0), s(1), s(2), s(3), s(4))
            }
            "openWS" -> b.openWS(s(0), s(1))
            "sendWsMessage" -> b.sendWsMessageOrClose(s(0), s(1))
            "closeWS" -> b.closeWS(s(0))
            "walletPay" -> b.walletPay(s(0), s(1), d(2), s(3), d(4))
            "walletAddress" -> b.walletAddress(s(0), s(1), s(2))
            else -> return false
        }
        if (m == "walletPay" || m == "walletAddress") RobloWallet.request.value?.let { if (it.uuid == s(0)) walletAsked(id) }
        return true
    }

    private fun rejectNow(p: Page, uuid: String, why: String) {
        if (!RobloBridge.validUuid(uuid)) return
        p.push(JSONObject().put("t", "js").put("fn", "onRejectPromise").put("args", JSONArray(listOf(uuid, why))))
    }

    // ------------------------------------------------------------------ Tor

    private fun socks(): InetSocketAddress? {
        val s = torSocks?.trim()?.ifEmpty { null } ?: return null
        val port = s.substringAfterLast(':').toIntOrNull() ?: return null
        return InetSocketAddress.createUnresolved(s.substringBeforeLast(':'), port)
    }

    @Volatile private var torCheck: Pair<Long, Boolean>? = null

    /** The Tor proxy answers (checked at most every 10 s). */
    fun torUp(): Boolean {
        if (lab) return true // the lab is on this machine: no Tor involved
        torCheck?.let { (at, up) -> if (System.currentTimeMillis() - at < 10_000) return up }
        val sa = socks()
        val up = sa != null && runCatching { Socket().use { it.connect(InetSocketAddress(sa.hostString, sa.port), 3000) }; true }.getOrDefault(false)
        torCheck = System.currentTimeMillis() to up
        return up
    }

    companion object {
        const val MAX_EVENTS = 20_000
        const val IDLE_MS = 90_000L
        private val MIME = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
            "wasm" to "application/wasm", "json" to "application/json", "mp3" to "audio/mpeg", "webp" to "image/webp", "png" to "image/png",
            "svg" to "image/svg+xml", "woff2" to "font/woff2", "woff" to "font/woff", "ttf" to "font/ttf", "txt" to "text/plain; charset=utf-8",
            "asc" to "text/plain; charset=utf-8", "ico" to "image/x-icon", "jpg" to "image/jpeg",
        )

        /**
         * The page's own policy (the app's, RobloAssets.CSP) plus `sandbox`: scripts and its own forms (the chat) run, links may
         * open new tabs, but the page has no origin of this server (no cookie, no wallet API, no
         * access to the wallet's page) even if it were opened on its own. Framed only by this server.
         */
        const val CSP = "default-src 'self'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; " +
            "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; media-src 'self' data: blob:; " +
            "font-src 'self' data:; connect-src 'self' data: blob:; worker-src 'self' blob:; " +
            "object-src 'none'; base-uri 'self'; form-action 'none'; frame-src 'none'; frame-ancestors 'self'; " +
            "sandbox allow-scripts allow-forms allow-popups allow-popups-to-escape-sandbox allow-downloads"

        /** Every async method of the bridge the page's shim forwards (the wallet ones only when offered). */
        val ASYNC = listOf("generateRoboname", "generateRobohash", "copyToClipboard", "shareText", "keepScreenOn", "getTorStatus",
            "getRecentLogs", "restart", "getEncryptedStorage", "setEncryptedStorage", "deleteEncryptedStorage", "sendRequest", "sendBinary",
            "getBinary", "sendText", "openWS", "sendWsMessage", "closeWS")

        /** The functions of window.AndroidRobosats the bridge's answers call (anything else is dropped). */
        val PAGE_CALLBACKS = setOf("onResolvePromise", "onRejectPromise", "onWSMessage", "onWsError", "onWsClose", "onNavigationIntent")

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

        /**
         * The bridge's call into the page, as it gives it to a WebView ("window.AndroidRobosats &&
         * window.AndroidRobosats.fn('a', 'b')", every argument a single-quoted literal made by
         * [RobloBridge.encodeForJavaScript]), read back into the function and its arguments; null
         * for anything else. The page never runs code from the server: it calls that function.
         */
        fun parseCall(js: String): Pair<String, List<String>>? {
            val m = Regex("""^window\.AndroidRobosats && window\.AndroidRobosats\.([A-Za-z]+)\((.*)\)$""", RegexOption.DOT_MATCHES_ALL).find(js.trim()) ?: return null
            val fn = m.groupValues[1].takeIf { it in PAGE_CALLBACKS } ?: return null
            val src = m.groupValues[2]
            val args = ArrayList<String>()
            var i = 0
            fun skipBlanks() { while (i < src.length && (src[i] == ' ' || src[i] == ',')) i++ }
            skipBlanks()
            while (i < src.length) {
                if (src[i] != '\'') return null
                i++
                val sb = StringBuilder()
                while (true) {
                    if (i >= src.length) return null
                    val c = src[i++]
                    if (c == '\'') break
                    if (c != '\\') { sb.append(c); continue }
                    if (i >= src.length) return null
                    when (val e = src[i++]) {
                        'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        'u' -> { if (i + 4 > src.length) return null; sb.append(src.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                }
                args.add(sb.toString())
                skipBlanks()
            }
            return fn to args
        }

        /**
         * The page's window.AndroidAppRobosats, first in its head. The client is the Android one: it
         * knows it is inside Kilowallet by the user agent ("AndroidRobosats Kilowallet/…"), so that
         * is what the page's navigator says. A sandboxed page has no storage of its own and can't
         * start a worker from a file of this server: localStorage/sessionStorage live in memory (the
         * client keeps its data in the bridge's storage anyway) and a worker starts from a small
         * script that loads the file. Each call goes to the wallet page (the parent), which passes
         * it on; the parent's events come back as calls of window.AndroidRobosats.
         */
        fun shim(info: JSONObject, explorer: String): String {
            val e = RobloBridge::encodeForJavaScript
            val methods = (ASYNC + RobloBridge.WALLET_FEATURES).joinToString(",") { "'$it'" }
            val callbacks = PAGE_CALLBACKS.joinToString(",") { "'$it'" }
            return """(function(){'use strict';var info=JSON.parse('${e(info.toString())}');var explorer='${e(explorer)}';""" +
                """try{var ua='AndroidRobosats Kilowallet/'+info.version+' (server) '+navigator.userAgent;Object.defineProperty(navigator,'userAgent',{get:function(){return ua;},configurable:true});}catch(x){}""" +
                """function mem(){var d=Object.create(null);return{getItem:function(k){return k in d?d[k]:null;},setItem:function(k,v){d[k]=String(v);},removeItem:function(k){delete d[k];},clear:function(){d=Object.create(null);},key:function(i){return Object.keys(d)[i]||null;},get length(){return Object.keys(d).length;}};}""" +
                """['localStorage','sessionStorage'].forEach(function(n){try{void window[n].length;}catch(x){Object.defineProperty(window,n,{value:mem(),configurable:true});}});""" +
                """var OW=window.Worker;if(OW){var NW=function(url,opts){var abs=new URL(String(url),document.baseURI).href;if(/^https?:/.test(abs)){var pre='Object.defineProperty(self,"location",{value:new URL('+JSON.stringify(abs)+'),configurable:true});importScripts('+JSON.stringify(abs)+');';return new OW(URL.createObjectURL(new Blob([pre],{type:'text/javascript'})),opts);}return new OW(url,opts);};NW.prototype=OW.prototype;window.Worker=NW;}""" +
                """function q(m,a){window.parent.postMessage({kw:'roblo',m:m,a:a},'*');}""" +
                """var A={hostInfo:function(){return JSON.stringify(info);},appVersion:function(){return info.version;},isClearnet:function(){return false;},""" +
                """hostExplorer:function(){return explorer;},takePendingNavigation:function(){return '';},setNetworkMode:function(p,c,h){q('setNetworkMode',[!!p,false,'']);}};""" +
                """[$methods].forEach(function(m){A[m]=function(){q(m,Array.prototype.slice.call(arguments));};});""" +
                // 0.16.5: the page's sendWsMessage(id, message) expects an answer at once; this bridge is
                // asynchronous, so it says "sent" and a send with no socket behind it closes that
                // connection from the server's side (sendWsMessageOrClose).
                """A.sendWsMessage=function(id,m){q('sendWsMessage',[id,m]);return true;};""" +
                """Object.defineProperty(window,'AndroidAppRobosats',{value:A,writable:false,configurable:false});""" +
                """var CB=[$callbacks];""" +
                """window.addEventListener('message',function(ev){if(ev.source!==window.parent)return;var d=ev.data;if(!d||typeof d!=='object')return;""" +
                """if(d.kw==='roblo-info'){if(d.info&&typeof d.info==='object'){info.features=Array.isArray(d.info.features)?d.info.features.map(String):info.features;}if(typeof d.explorer==='string')explorer=d.explorer;return;}""" +
                """if(d.kw!=='roblo-ev'||CB.indexOf(d.fn)<0||!Array.isArray(d.args))return;var R=window.AndroidRobosats;if(R&&typeof R[d.fn]==='function')R[d.fn].apply(R,d.args.map(String));});""" +
                """window.parent.postMessage({kw:'roblo-ready'},'*');})();"""
        }
    }
}
