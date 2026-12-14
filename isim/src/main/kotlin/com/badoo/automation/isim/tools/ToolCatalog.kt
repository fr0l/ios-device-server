package com.badoo.automation.isim.tools

internal object ToolCatalog {
    val all: List<Tool> =
        LeaseTools.all + AppTools.all + UiTools.all + ObservationTools.all + FeedbackTools.all + TestRunTools.all

    fun byName(name: String): Tool? = all.firstOrNull { it.name == name }
}
