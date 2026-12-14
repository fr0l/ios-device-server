package com.badoo.automation.isim.client

import kotlinx.serialization.json.JsonObject

/** Typed, agent-actionable failure; [code] is stable, [message] is for humans. */
internal class ApiException(
    val code: String,
    override val message: String,
    val details: JsonObject? = null,
    val retryAfterSeconds: Long? = null,
) : RuntimeException(message)
