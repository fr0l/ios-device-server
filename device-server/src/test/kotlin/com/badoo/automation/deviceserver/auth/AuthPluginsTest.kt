package com.badoo.automation.deviceserver.auth

import com.badoo.automation.deviceserver.installStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class AuthPluginsTest {
    private val alice = AuthPrincipal("alice", setOf(Scope.LEASE), 3)
    private val bob = AuthPrincipal("bob", setOf(Scope.LEASE), 3)
    private val ops = AuthPrincipal("ops", setOf(Scope.ADMIN), null)
    private val reader = AuthPrincipal("reader", setOf(Scope.TESTS), 3)
    private val nobody = AuthPrincipal("nobody", emptySet(), 3)
    private val store: TokenStore = mock<TokenStore>().also { store ->
        listOf(alice, bob, ops, reader, nobody).forEach { whenever(store.principalFor("${it.name}-token")).thenReturn(it) }
    }
    private val owners = mapOf("lease-1" to "alice")

    private fun app(config: AuthConfig = AuthConfig(tokensFile = "unused"), test: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                install(ContentNegotiation) { jackson() }
                install(IgnoreTrailingSlash)
                installStatusPages()
                install(BearerAuthentication) {
                    authenticator = Authenticator(config, if (config.tokensFile == null) null else store)
                }
                routing {
                    get("status") { call.respondText("up") }
                    get("status/config") { call.respondText(call.authPrincipal().name) }
                    post("quitquitquit") {
                        call.requireScope(Scope.ADMIN)
                        call.respondText("bye")
                    }
                    route("devices") {
                        install(RequireScope) { scope = Scope.LEASE }
                        get { call.respondText(call.authPrincipal().name) }
                        route("{ref}") {
                            install(LeaseOwnership) { ownerOf = owners::get }
                            get { call.respondText("ok ${call.parameters["ref"]}") }
                        }
                    }
                }
            }
            test()
        }

    private suspend fun ApplicationTestBuilder.get(path: String, token: String?): HttpResponse =
        client.get(path) { token?.let { header(HttpHeaders.Authorization, "Bearer $it") } }

    @Test
    fun statusStaysOpen() = app {
        assertEquals(HttpStatusCode.OK, get("/status", null).status)
        assertEquals(HttpStatusCode.OK, get("/status/", null).status)
    }

    @Test
    fun everyOtherRouteNeedsToken() = app {
        val response = get("/status/config", null)

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.headers[HttpHeaders.WWWAuthenticate].orEmpty().startsWith("Bearer"))
        assertTrue(response.bodyAsText().contains("AuthenticationException"))
        assertEquals(HttpStatusCode.Unauthorized, get("/status/config", "wrong").status)
        assertEquals(HttpStatusCode.Unauthorized, get("/unknown-route", null).status)
        assertEquals("alice", get("/status/config", "alice-token").bodyAsText())
    }

    @Test
    fun principalWithoutScopesIsForbiddenEverywhere() = app {
        assertEquals(HttpStatusCode.Forbidden, get("/status/config", "nobody-token").status)
        assertEquals(HttpStatusCode.OK, get("/status", "nobody-token").status)
    }

    @Test
    fun devicesNeedLeaseScope() = app {
        assertEquals(HttpStatusCode.Forbidden, get("/devices", "reader-token").status)
        assertEquals(HttpStatusCode.OK, get("/devices", "alice-token").status)
        assertEquals(HttpStatusCode.OK, get("/devices", "ops-token").status)
    }

    @Test
    fun leaseBelongsToItsOwner() = app {
        assertEquals("ok lease-1", get("/devices/lease-1", "alice-token").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, get("/devices/lease-1", "bob-token").status)
        assertEquals(HttpStatusCode.OK, get("/devices/lease-1", "ops-token").status)
        assertEquals(HttpStatusCode.OK, get("/devices/unknown", "bob-token").status)
    }

    @Test
    fun adminRoutesNeedAdminScope() = app {
        val forbidden = client.post("/quitquitquit") { header(HttpHeaders.Authorization, "Bearer alice-token") }
        val allowed = client.post("/quitquitquit") { header(HttpHeaders.Authorization, "Bearer ops-token") }

        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        assertEquals(HttpStatusCode.OK, allowed.status)
    }

    @Test
    fun legacyModeLetsAnonymousDoEverything() = app(AuthConfig.LEGACY) {
        assertEquals(HttpStatusCode.OK, client.post("/quitquitquit").status)
        assertEquals(HttpStatusCode.OK, get("/devices/lease-1", null).status)
        assertEquals(AuthPrincipal.ANONYMOUS_NAME, get("/devices", "anything").bodyAsText())
    }
}
