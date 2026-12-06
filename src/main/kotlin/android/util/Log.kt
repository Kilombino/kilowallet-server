package android.util

/**
 * The app's ROBLO code logs with Android's Log. On the server those lines go to the open ROBLO
 * page's own "Recent logs" ([sink], set by Roblo.kt), never to the container's output: they hold
 * nothing secret (the bridge logs a host and a path, never a token or a body), but they say which
 * coordinators this node talks to.
 */
object Log {
    @Volatile var sink: ((String) -> Unit)? = null
    @JvmStatic fun i(tag: String, msg: String): Int { sink?.invoke("$tag: $msg"); return 0 }
    @JvmStatic fun w(tag: String, msg: String): Int { sink?.invoke("$tag: $msg"); return 0 }
    @JvmStatic fun e(tag: String, msg: String): Int { sink?.invoke("$tag: $msg"); return 0 }
    @JvmStatic fun d(tag: String, msg: String): Int = 0
}
