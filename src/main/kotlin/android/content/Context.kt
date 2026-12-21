package android.content

/**
 * Only for RobloStore.of (the phone's store), which the server never calls: Roblo.kt builds its
 * RobloStore on a file of its own. Present so the shared file compiles; using it fails loudly.
 */
abstract class Context {
    abstract val applicationContext: Context
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    companion object { const val MODE_PRIVATE = 0 }
}

interface SharedPreferences {
    fun getString(key: String, def: String?): String?
    fun edit(): Editor
    val all: Map<String, *>
    interface Editor {
        fun putString(key: String, value: String): Editor
        fun remove(key: String): Editor
        fun commit(): Boolean
        /** As Android: written in the background (here, at once). */
        fun apply() { commit() }
    }
}
