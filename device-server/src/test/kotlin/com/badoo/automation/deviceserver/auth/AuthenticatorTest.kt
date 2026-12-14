package com.badoo.automation.deviceserver.auth

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertFailsWith

class AuthenticatorTest {
    private val agent = AuthPrincipal("agent", setOf(Scope.LEASE), 3)
    private val store: TokenStore = mock<TokenStore>().also { whenever(it.principalFor("good")).thenReturn(agent) }

    @Test
    fun bearerTokenResolvesPrincipal() {
        val authenticator = Authenticator(AuthConfig(tokensFile = "unused"), store)

        assertEquals(agent, authenticator.authenticate("Bearer good"))
        assertEquals(agent, authenticator.authenticate("bearer   good "))
    }

    @Test
    fun requiredAuthRejectsMissingToken() {
        val authenticator = Authenticator(AuthConfig(tokensFile = "unused"), store)

        assertFailsWith<AuthenticationException> { authenticator.authenticate(null) }
        assertFailsWith<AuthenticationException> { authenticator.authenticate("") }
    }

    @Test
    fun invalidOrMalformedTokenIsRejectedWhenRequired() {
        val authenticator = Authenticator(AuthConfig(tokensFile = "unused"), store)

        assertFailsWith<AuthenticationException> { authenticator.authenticate("Bearer bad") }
        assertFailsWith<AuthenticationException> { authenticator.authenticate("Basic Zm9vOmJhcg==") }
    }

    @Test
    fun unknownTokenIsAnonymousWhenOptional() {
        // Legacy clients send whatever DEVICE_SERVER_AUTH_TOKEN holds; they keep working during the rollout.
        val authenticator = Authenticator(AuthConfig(required = false, tokensFile = "unused"), store)

        assertEquals(AuthPrincipal.ANONYMOUS_NAME, authenticator.authenticate("Bearer bad").name)
        assertEquals(AuthPrincipal.ANONYMOUS_NAME, authenticator.authenticate("Basic Zm9vOmJhcg==").name)
        assertEquals(agent, authenticator.authenticate("Bearer good"))
    }

    @Test
    fun optionalAuthFallsBackToAnonymous() {
        val authenticator = Authenticator(AuthConfig(required = false, anonymousLeaseQuota = 2), store)

        assertEquals(AuthPrincipal(AuthPrincipal.ANONYMOUS_NAME, setOf(Scope.LEASE), 2), authenticator.authenticate(null))
    }

    @Test
    fun legacyModeGivesAnonymousEveryScopeWithoutQuota() {
        val anonymous = Authenticator(AuthConfig.LEGACY, null).authenticate(null)

        assertEquals(Scope.entries.toSet(), anonymous.scopes)
        assertEquals(null, anonymous.leaseQuota)
    }

    @Test
    fun requiredAuthWithoutTokensFails() {
        assertFailsWith<IllegalStateException> { Authenticator(AuthConfig(required = true), null) }
    }

    @Test
    fun adminImpliesEveryScope() {
        val admin = AuthPrincipal("ops", setOf(Scope.ADMIN), null)

        Scope.entries.forEach { admin.requireScope(it) }
        assertFailsWith<ForbiddenException> { agent.requireScope(Scope.ADMIN) }
    }
}
