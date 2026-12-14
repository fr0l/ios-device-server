package com.badoo.automation.deviceserver.auth

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The `auth` block of the server config. Without the block the server runs in [LEGACY] mode: every caller is the
 * anonymous principal with every scope, as before authentication existed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AuthConfig(
    /**
     * When false, a request without a known token runs as the anonymous principal, so legacy clients that send
     * arbitrary tokens keep working during a rollout. When true, such a request gets 401.
     */
    val required: Boolean = true,

    /** JSON file with hashed tokens, readable by the server's user only (0600). */
    @JsonProperty("tokens_file")
    val tokensFile: String? = null,

    @JsonProperty("default_lease_quota")
    val defaultLeaseQuota: Int = 3,

    @JsonProperty("anonymous_scopes")
    val anonymousScopes: Set<String> = setOf(Scope.LEASE.id),

    /** Absent: anonymous callers have no lease quota. */
    @JsonProperty("anonymous_lease_quota")
    val anonymousLeaseQuota: Int? = null
) {
    companion object {
        val LEGACY = AuthConfig(required = false, anonymousScopes = Scope.entries.map { it.id }.toSet())
    }
}
