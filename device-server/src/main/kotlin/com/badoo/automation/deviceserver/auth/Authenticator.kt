package com.badoo.automation.deviceserver.auth

import org.slf4j.LoggerFactory

/**
 * Turns an `Authorization` header into a principal, following the `auth` config. When auth is not required, a request
 * without a known token runs as the anonymous principal, so clients that send arbitrary tokens keep working.
 */
class Authenticator(private val config: AuthConfig, private val tokenStore: TokenStore?) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val anonymous = AuthPrincipal(
        AuthPrincipal.ANONYMOUS_NAME,
        config.anonymousScopes.map(Scope::parse).toSet(),
        config.anonymousLeaseQuota
    )

    init {
        check(!config.required || tokenStore != null) { "auth.required is true but auth.tokens_file is not set" }
    }

    fun authenticate(authorization: String?): AuthPrincipal {
        if (authorization.isNullOrBlank()) return anonymousOr("Bearer token required")

        val parts = authorization.trim().split(Regex("\\s+"), limit = 2)
        if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) {
            return anonymousOr("Authorization must be \"Bearer <token>\"")
        }
        return tokenStore?.principalFor(parts[1].trim()) ?: anonymousOr("Invalid bearer token")
    }

    private fun anonymousOr(failure: String): AuthPrincipal {
        if (config.required) throw AuthenticationException(failure)
        if (tokenStore != null) logger.debug("$failure; continuing as ${anonymous.name}")
        return anonymous
    }
}
