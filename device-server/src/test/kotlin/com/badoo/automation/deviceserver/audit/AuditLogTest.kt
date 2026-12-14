package com.badoo.automation.deviceserver.audit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.badoo.automation.deviceserver.auth.AuthConfig
import com.badoo.automation.deviceserver.auth.AuthPrincipal
import com.badoo.automation.deviceserver.auth.Authenticator
import com.badoo.automation.deviceserver.auth.BearerAuthentication
import com.badoo.automation.deviceserver.auth.LeaseOwnership
import com.badoo.automation.deviceserver.auth.Scope
import com.badoo.automation.deviceserver.auth.TokenStore
import com.badoo.automation.deviceserver.installStatusPages
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory

class AuditLogTest {
    private val appender = ListAppender<ILoggingEvent>()
    private val auditLogger = LoggerFactory.getLogger(AUDIT_LOGGER_NAME) as Logger
    private val store: TokenStore = mock<TokenStore>().also {
        whenever(it.principalFor("alice-token")).thenReturn(AuthPrincipal("alice", setOf(Scope.LEASE), 3))
    }

    @Before
    fun attach() {
        appender.start()
        auditLogger.addAppender(appender)
    }

    @After
    fun detach() {
        auditLogger.detachAppender(appender)
    }

    private fun fields(event: ILoggingEvent): String = event.markerList.orEmpty()
        .filterIsInstance<MapEntriesAppendingMarker>().joinToString { it.toString() }

    private fun audited(test: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { jackson() }
            installStatusPages()
            install(BearerAuthentication) { authenticator = Authenticator(AuthConfig(tokensFile = "unused"), store) }
            install(AuditLog)
            routing {
                get("devices") { call.respondText("list") }
                post("devices/deploy_app") {
                    call.auditDetail("app_url", redactUrl("https://user:pw@ci.example.com/a.zip?token=x"))
                    call.respondText("ok")
                }
                route("devices/{ref}") {
                    install(LeaseOwnership) { ownerOf = { "alice" } }
                    delete { call.respondText("released") }
                }
            }
        }
        test()
    }

    @Test
    fun mutatingCallsAreAuditedWithPrincipalRefAndStatus() = audited {
        client.delete("/devices/lease-1") { header(HttpHeaders.Authorization, "Bearer alice-token") }

        val event = appender.list.single()
        val fields = fields(event)
        assertTrue(fields, fields.contains("principal=alice"))
        assertTrue(fields, fields.contains("deviceRef=lease-1"))
        assertTrue(fields, fields.contains("http_status=200"))
        assertTrue(fields, fields.contains("http_method=DELETE"))
        assertTrue(fields, fields.contains("client_ip="))
    }

    @Test
    fun readsAreNotAuditedButRejectionsAre() = audited {
        client.get("/devices") { header(HttpHeaders.Authorization, "Bearer alice-token") }
        assertTrue(appender.list.isEmpty())

        client.get("/devices")
        val fields = fields(appender.list.single())
        assertTrue(fields, fields.contains("http_status=401"))
        assertTrue(fields, fields.contains("principal=-"))
    }

    @Test
    fun detailsAreAddedAndUrlsRedacted() = audited {
        client.post("/devices/deploy_app") { header(HttpHeaders.Authorization, "Bearer alice-token") }

        val fields = fields(appender.list.single())
        assertTrue(fields, fields.contains("app_url=https://ci.example.com/a.zip"))
        assertFalse(fields, fields.contains("pw"))
        assertFalse(fields, fields.contains("token=x"))
    }

    @Test
    fun redactsUnparseableUrlsCompletely() {
        assertEquals("<invalid url>", redactUrl("http://[bad"))
    }
}
