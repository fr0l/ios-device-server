package com.badoo.automation.deviceserver.auth

/** The caller of a request. [leaseQuota] is the cap on its concurrent leases; null means no cap. */
data class AuthPrincipal(
    val name: String,
    val scopes: Set<Scope>,
    val leaseQuota: Int?
) {
    val isAdmin: Boolean get() = Scope.ADMIN in scopes

    fun has(scope: Scope): Boolean = isAdmin || scope in scopes

    fun requireScope(scope: Scope) {
        if (!has(scope)) {
            throw ForbiddenException("Principal \"$name\" lacks the \"${scope.id}\" scope")
        }
    }

    companion object {
        const val ANONYMOUS_NAME = "anonymous"
    }
}

/** No credentials, or credentials that match no principal: HTTP 401. */
class AuthenticationException(message: String) : RuntimeException(message)

/** Authenticated, but not allowed to do this: HTTP 403. */
class ForbiddenException(message: String) : RuntimeException(message)

/** The principal already holds as many leases as its quota allows: HTTP 429. */
class QuotaExceededException(message: String) : RuntimeException(message)
