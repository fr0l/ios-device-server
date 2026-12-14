package com.badoo.automation.deviceserver.auth

import com.badoo.automation.deviceserver.data.DeviceRef
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey

private val PrincipalKey = AttributeKey<AuthPrincipal>("AuthPrincipal")
internal val LeaseRefKey = AttributeKey<DeviceRef>("LeaseRef")

/** Health routes the hub, monitoring and deployment call without a token. */
private val OPEN_GET_PATHS = setOf("/status", "/status/health", "/status/health/metrics")

class BearerAuthenticationConfig {
    lateinit var authenticator: Authenticator
}

/** Authenticates every request except [OPEN_GET_PATHS], so routes are closed unless listed there. */
val BearerAuthentication = createApplicationPlugin("BearerAuthentication", ::BearerAuthenticationConfig) {
    val authenticator = pluginConfig.authenticator
    onCall { call ->
        if (call.request.httpMethod == HttpMethod.Get && call.request.path().trimEnd('/') in OPEN_GET_PATHS) {
            return@onCall
        }
        val principal = authenticator.authenticate(call.request.headers[HttpHeaders.Authorization])
        call.attributes.put(PrincipalKey, principal)
        // A principal without scopes may do nothing, not even read routes that check no scope
        if (principal.scopes.isEmpty()) throw ForbiddenException("Principal \"${principal.name}\" has no scopes")
    }
}

fun ApplicationCall.authPrincipal(): AuthPrincipal =
    attributes.getOrNull(PrincipalKey) ?: throw AuthenticationException("Request is not authenticated")

internal fun ApplicationCall.authPrincipalOrNull(): AuthPrincipal? = attributes.getOrNull(PrincipalKey)

fun ApplicationCall.requireScope(scope: Scope) = authPrincipal().requireScope(scope)

class RequireScopeConfig {
    var scope: Scope? = null
}

/** Every route below the one it is installed in needs [RequireScopeConfig.scope]. */
val RequireScope = createRouteScopedPlugin("RequireScope", ::RequireScopeConfig) {
    val scope = checkNotNull(pluginConfig.scope) { "RequireScope needs a scope" }
    onCall { call -> call.requireScope(scope) }
}

class LeaseOwnershipConfig {
    /** The principal name a lease ref belongs to, or null when no lease has that ref. */
    lateinit var ownerOf: (DeviceRef) -> String?
}

/** Installed in a `{ref}` route: only the lease owner or an admin gets past it. Unknown refs fall through to 404. */
val LeaseOwnership = createRouteScopedPlugin("LeaseOwnership", ::LeaseOwnershipConfig) {
    val ownerOf = pluginConfig.ownerOf
    onCall { call ->
        val ref = call.parameters["ref"] ?: return@onCall
        call.attributes.put(LeaseRefKey, ref)
        val principal = call.authPrincipal()
        val owner = ownerOf(ref)
        if (!principal.isAdmin && owner != null && owner != principal.name) {
            throw ForbiddenException("Lease $ref belongs to another principal")
        }
    }
}
