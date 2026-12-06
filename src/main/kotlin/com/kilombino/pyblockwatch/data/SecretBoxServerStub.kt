package com.kilombino.pyblockwatch.data

/**
 * The phone's keystore box, which RobloStore.of uses on Android. The server seals the ROBLO store
 * with a key of its own (Roblo.kt); this one is never used here and refuses if it ever were.
 */
object SecretBox {
    fun seal(plain: String): String? = error("SecretBox is the phone's keystore: not on the server")
    fun open(sealed: String): String? = error("SecretBox is the phone's keystore: not on the server")
}
