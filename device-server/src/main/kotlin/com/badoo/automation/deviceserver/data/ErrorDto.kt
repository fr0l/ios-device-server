package com.badoo.automation.deviceserver.data

import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.PoolNotReadyException
import com.fasterxml.jackson.annotation.JsonInclude

data class ErrorDto(
        val type: String,
        val message: String?,
        val stackTrace: List<String>,
        /** Stable error code of the agent API, e.g. `selector_not_found`. */
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val code: String? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val details: Map<String, Any?>? = null
)

fun Throwable.toDto(): ErrorDto {
    return ErrorDto(
            type = this.javaClass.name,
            message = this.message ?: "",
            stackTrace = this.stackTrace
                .takeWhile {
                    !it.className.startsWith("io.ktor")
                }
                .map { it.toString() },
            code = errorCode(),
            details = (this as? AgentException)?.details?.takeIf { it.isNotEmpty() }
    )
}

private fun Throwable.errorCode(): String? = when (this) {
    is AgentException -> errorCode.code
    is LeaseExpiredException -> "lease_expired"
    is DeviceNotFoundException -> "not_found"
    is PoolNotReadyException -> "pool_not_ready"
    else -> null
}
