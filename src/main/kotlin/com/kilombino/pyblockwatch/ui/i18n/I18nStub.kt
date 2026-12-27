package com.kilombino.pyblockwatch.ui.i18n

/**
 * The one name of the app's I18n that the shared code reads here: JoinMarket.jarName marks a jar's name as a proper
 * name, never translated (Unicode isolates, drawn as nothing). The page translates on its own (i18n.js) and shows the
 * jar names as they are.
 */
object I18n {
    fun keep(name: String): String = "⁨$name⁩"
}
