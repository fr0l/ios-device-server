package com.badoo.automation.deviceserver.audit

import com.badoo.automation.deviceserver.LogMarkers
import com.badoo.automation.deviceserver.auth.LeaseRefKey
import com.badoo.automation.deviceserver.auth.authPrincipalOrNull
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.ConcurrentHashMap

/** Logger of audit events; route it to its own appender in the logback config to keep them apart. */
const val AUDIT_LOGGER_NAME = "audit"

private val AuditDetailsKey = AttributeKey<MutableMap<String, String>>("AuditDetails")
private val READ_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)
private val REJECTIONS = setOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)

/** Adds a field, such as an artifact URL or sha256, to this call's audit event. Never pass secrets. */
fun ApplicationCall.auditDetail(key: String, value: String) {
    attributes.computeIfAbsent(AuditDetailsKey) { ConcurrentHashMap() }[key] = value
}

/** Writes one structured event per mutating call, and per rejected (401/403) call of any method. */
val AuditLog = createApplicationPlugin("AuditLog") {
    val logger = LoggerFactory.getLogger(AUDIT_LOGGER_NAME)
    on(ResponseSent) { call ->
        val status = call.response.status()
        if (call.request.httpMethod in READ_METHODS && status !in REJECTIONS) return@on

        val principal = call.authPrincipalOrNull()?.name ?: "-"
        val ref = call.attributes.getOrNull(LeaseRefKey)
        val fields = linkedMapOf<String, Any?>(
            "audit" to true,
            LogMarkers.PRINCIPAL to principal,
            "http_method" to call.request.httpMethod.value,
            "http_path" to call.request.path(),
            "http_status" to status?.value,
            "client_ip" to call.request.origin.remoteAddress,
            LogMarkers.DEVICE_REF to ref
        )
        call.attributes.getOrNull(AuditDetailsKey)?.let { fields.putAll(it) }

        logger.info(
            MapEntriesAppendingMarker(fields),
            "AUDIT $principal ${call.request.httpMethod.value} ${call.request.path()} -> ${status?.value}"
        )
    }
}

/** The URL without credentials, query or fragment, which may carry tokens. */
fun redactUrl(url: String): String =
    try {
        val uri = URI(url)
        URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString()
    } catch (e: URISyntaxException) {
        "<invalid url>"
    }
