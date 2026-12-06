package android.webkit

/** Marks the bridge's methods the page may call (on the server: the closed list in Roblo.kt's dispatch). */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class JavascriptInterface
