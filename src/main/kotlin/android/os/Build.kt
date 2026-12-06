package android.os

/** What the bridge's "Recent logs" says about the device: on the server, the system it runs on. */
object Build {
    @JvmField val MANUFACTURER: String = "Kilowallet server"
    @JvmField val MODEL: String = System.getProperty("os.arch") ?: ""
    object VERSION {
        @JvmField val RELEASE: String = System.getProperty("os.name") ?: ""
    }
}
