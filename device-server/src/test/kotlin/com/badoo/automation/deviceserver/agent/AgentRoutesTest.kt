package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.agent.apps.AppInstallFlow
import com.badoo.automation.deviceserver.agent.apps.AppService
import com.badoo.automation.deviceserver.agent.apps.InstallResult
import com.badoo.automation.deviceserver.agent.apps.LeaseProvisioner
import com.badoo.automation.deviceserver.agent.driver.Frame
import com.badoo.automation.deviceserver.agent.driver.InteractionService
import com.badoo.automation.deviceserver.agent.driver.PointerRequest
import com.badoo.automation.deviceserver.agent.driver.PointerResult
import com.badoo.automation.deviceserver.agent.driver.UiElement
import com.badoo.automation.deviceserver.agent.driver.UiTreeView
import com.badoo.automation.deviceserver.agent.observe.ArtifactStore
import com.badoo.automation.deviceserver.agent.observe.CrashReports
import com.badoo.automation.deviceserver.agent.observe.LogReader
import com.badoo.automation.deviceserver.agent.observe.ScreenshotService
import com.badoo.automation.deviceserver.agent.observe.VideoRecordings
import com.badoo.automation.deviceserver.artifacts.AppSource
import com.badoo.automation.deviceserver.artifacts.ArtifactService
import com.badoo.automation.deviceserver.artifacts.InstallableApp
import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.installStatusPages
import com.badoo.automation.deviceserver.json
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration

class AgentRoutesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ref = "11111111-2222-3333-4444-555555555555-host"
    private val target = LeaseTarget(ref, "UDID-1", URI("http://127.0.0.1:43000/"))
    private val screenshots = mock<ScreenshotService>()
    private val logs = mock<LogReader>()
    private val apps = mock<AppService>()
    private val installFlow = mock<AppInstallFlow>()
    private val artifacts = mock<ArtifactService>()
    private val interaction = mock<InteractionService>()
    private val store by lazy { ArtifactStore(tmp.root, Duration.ofDays(3), Clock.systemUTC()) }
    private var targetLookups = 0

    private fun agentApp(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val agent = AgentModule(
            screenshots, mock<VideoRecordings>(), logs, mock<CrashReports>(), apps, artifacts, installFlow,
            interaction, store, mock<LeaseProvisioner>(), targets = { targetLookups++; target }
        )
        application {
            install(ContentNegotiation) { jackson() }
            installStatusPages()
            routing {
                route("artifacts") { agentArtifactRoutes(agent) }
                route("devices/{ref}") { agentLeaseRoutes(agent) }
            }
        }
        test()
    }

    @Test
    fun screenshotReturnsImageWithArtifactUrl() = agentApp {
        val file = store.newFile(ref, "screenshot", "png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        whenever(screenshots.capture(target, ScreenshotService.Format.Jpeg, true)).thenReturn(ScreenshotService.Screenshot(file, ScreenshotService.Format.Jpeg))

        val response = client.get("/devices/$ref/screenshot?format=jpeg&size=scaled")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("image/jpeg", response.headers["Content-Type"])
        assertEquals("/devices/$ref/artifacts/${file.name}", response.headers["X-Artifact-Url"])
        assertEquals(AGENT_API_VERSION, response.headers["X-Agent-Api-Version"])
        assertEquals(3, response.readRawBytes().size)
    }

    @Test
    fun artifactIsServedWithoutTheLease() = agentApp {
        val file = store.newFile(ref, "video", "mp4").apply { writeText("mp4") }

        val response = client.get("/devices/$ref/artifacts/${file.name}")

        assertEquals("mp4", response.bodyAsText())
        assertEquals(0, targetLookups)
    }

    @Test
    fun tapPassesSelectorAndReturnsResult() = agentApp {
        whenever(interaction.tap(target, PointerRequest(identifier = "login"))).thenReturn(PointerResult(true, 1.0, 2.0, "Button id=login"))

        val response = client.post("/devices/$ref/ui/tap") {
            contentType(ContentType.Application.Json)
            setBody("""{"identifier":"login"}""")
        }

        val body = json(response.bodyAsText())
        assertEquals(true, body["ok"].asBoolean())
        assertEquals("Button id=login", body["element"].asText())
    }

    @Test
    fun selectorNotFoundIsTyped404() = agentApp {
        whenever(interaction.tap(any(), any())).thenThrow(
            AgentException(AgentErrorCode.SelectorNotFound, "No element", mapOf("candidates" to listOf("Button 'A'")))
        )

        val response = client.post("/devices/$ref/ui/tap") {
            contentType(ContentType.Application.Json)
            setBody("""{"label":"B"}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        val error = json(response.bodyAsText())["error"]
        assertEquals("selector_not_found", error["code"].asText())
        assertEquals("Button 'A'", error["details"]["candidates"][0].asText())
    }

    @Test
    fun invalidJsonIsInvalidArgument() = agentApp {
        val response = client.post("/devices/$ref/ui/type") {
            contentType(ContentType.Application.Json)
            setBody("""{"nope":1}""")
        }

        assertEquals(422, response.status.value)
        assertEquals("invalid_argument", json(response.bodyAsText())["error"]["code"].asText())
    }

    @Test
    fun treeCompactIsText() = agentApp {
        val root = UiElement(type = "Application", label = "MyApp", frame = Frame(0.0, 0.0, 10.0, 10.0))
        whenever(interaction.tree(target, UiTreeView.Options(maxNodes = 50, match = "x"))).thenReturn(UiTreeView.View(root, 0))

        val response = client.get("/devices/$ref/ui/tree?max_nodes=50&match=x")

        assertEquals("Application 'MyApp' (0,0 10x10)", response.bodyAsText())
        assertTrue(response.headers["Content-Type"]!!.startsWith("text/plain"))
    }

    @Test
    fun treeJsonWrapsRootAndTruncation() = agentApp {
        val root = UiElement(type = "Application", frame = Frame(0.0, 0.0, 10.0, 10.0))
        whenever(interaction.tree(any(), any())).thenReturn(UiTreeView.View(root, 3))

        val body = json(client.get("/devices/$ref/ui/tree?format=json").bodyAsText())

        assertEquals("Application", body["tree"]["type"].asText())
        assertEquals(3, body["truncated"].asInt())
    }

    @Test
    fun installPassesSourceAndLaunch() = agentApp {
        val app = InstallableApp("a".repeat(64), 1, false, "com.example.app", "1", "2", "teamcity:1/a.zip", File("x"))
        whenever(installFlow.install(eq(target), eq(AppSource(teamcityBuildId = 1)), any())).thenReturn(InstallResult(app, 1234))

        val response = client.post("/devices/$ref/apps/install") {
            contentType(ContentType.Application.Json)
            setBody("""{"teamcity_build_id":1,"launch":{"env":{"A":"b"}}}""")
        }

        val body = json(response.bodyAsText())
        assertEquals("com.example.app", body["bundle_id"].asText())
        assertEquals(1234, body["install_ms"].asInt())
        assertEquals(false, body.has("appDir"))
        verify(installFlow).install(target, AppSource(teamcityBuildId = 1), AppService.LaunchRequest(env = mapOf("A" to "b")))
    }

    @Test
    fun appLogNeedsBundleId() = agentApp {
        assertEquals(422, client.get("/devices/$ref/app_log").status.value)
    }

    @Test
    fun appLogResolvesExecutable() = agentApp {
        whenever(apps.executable(target, "com.example.app")).thenReturn("MyApp")
        whenever(logs.appLog(target, "MyApp", Duration.ofMinutes(5), 20)).thenReturn("a\nb")

        val response = client.get("/devices/$ref/app_log?bundle_id=com.example.app&since=5m&tail=20")

        assertEquals("a\nb", response.bodyAsText())
    }

    @Test
    fun uploadStreamsBodyAndLookupReportsMissingApps() = agentApp {
        val sha = "a".repeat(64)
        val app = InstallableApp(sha, 3, false, "com.example.app", "1", null, "upload:$sha", File("/tmp/My.app"))
        var received: ByteArray? = null
        whenever(artifacts.maxUploadBytes).thenReturn(10)
        whenever(artifacts.upload(eq(sha), any())).thenAnswer { received = it.getArgument<java.io.InputStream>(1).readBytes(); app }

        val put = client.put("/artifacts/apps/$sha") { setBody(byteArrayOf(1, 2, 3)) }
        val missing = client.get("/artifacts/apps/$sha")
        val tooLarge = client.put("/artifacts/apps/$sha") { setBody(ByteArray(11)) }

        assertEquals(HttpStatusCode.OK, put.status)
        assertTrue(put.bodyAsText().contains("\"bundle_id\":\"com.example.app\""))
        assertEquals(listOf<Byte>(1, 2, 3), received?.toList())
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("artifact_not_found"))
        assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
        assertTrue(tooLarge.bodyAsText().contains("artifact_too_large"))
    }
}
