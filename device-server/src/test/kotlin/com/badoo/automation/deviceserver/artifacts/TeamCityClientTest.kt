package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class TeamCityClientTest {
    private val teamCity = MockWebServer()
    private val other = MockWebServer()
    private lateinit var client: TeamCityClient

    @Before
    fun setUp() {
        teamCity.start()
        other.start()
        val base = teamCity.url("/").toString()
        client = TeamCityClient(base, token = { "secret-token" }, policy = AllowedHostsPolicy(listOf(teamCity.hostName)).portBound(teamCity.port))
    }

    @After
    fun tearDown() {
        teamCity.close()
        other.close()
    }

    @Test
    fun buildIsReadWithToken() {
        teamCity.enqueue(MockResponse(body = """{"id":33012345,"number":"7.1.0","buildTypeId":"App_Simulator"}"""))

        val build = client.build(33012345)

        assertEquals(TeamCityClient.Build(33012345, "App_Simulator", "7.1.0"), build)
        val request = teamCity.takeRequest()
        assertEquals("/app/rest/builds/id:33012345", request.url.encodedPath)
        assertEquals("id,number,buildTypeId", request.url.queryParameter("fields"))
        assertEquals("Bearer secret-token", request.headers["Authorization"])
    }

    @Test
    fun artifactsKeepFilesOnly() {
        teamCity.enqueue(
            MockResponse(body = """{"file":[{"fullName":"dir"},{"fullName":"dir/App-iphonesimulator.zip","size":10},{"fullName":"x.sha256","size":64}]}""")
        )

        assertEquals(
            listOf(TeamCityClient.ArtifactFile("dir/App-iphonesimulator.zip", 10), TeamCityClient.ArtifactFile("x.sha256", 64)),
            client.artifacts(1)
        )
    }

    @Test
    fun missingIsNull() {
        teamCity.enqueue(MockResponse(code = 404))

        assertNull(client.getText(client.downloadUrl("App_Simulator", 1, "a.zip.sha256")))
    }

    @Test
    fun rejectedTokenIsTeamCityUnavailable() {
        teamCity.enqueue(MockResponse(code = 401))

        val e = runCatching { client.build(1) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.TeamCityUnavailable, e.errorCode)
    }

    @Test
    fun redirectToAnotherHostIsRefusedAndGetsNoToken() {
        teamCity.enqueue(MockResponse(code = 302, headers = okhttp3.Headers.headersOf("Location", other.url("/steal").toString())))
        other.enqueue(MockResponse(body = "x"))

        val e = runCatching { client.getText(client.downloadUrl("App_Simulator", 1, "a.zip")) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.ArtifactSourceNotAllowed, e.errorCode)
        assertEquals(0, other.requestCount)
    }

    @Test
    fun downloadUrlRoundTrips() {
        val url = client.downloadUrl("App_Simulator", 33012345, "dir/App-iphonesimulator.zip")

        assertEquals("/repository/download/App_Simulator/33012345:id/dir/App-iphonesimulator.zip", url.encodedPath)
        assertEquals(Triple("App_Simulator", 33012345L, "dir/App-iphonesimulator.zip"), client.parseDownloadUrl(url))
        assertNull(client.parseDownloadUrl(other.url("/repository/download/App_Simulator/1:id/a.zip")))
        assertNull(client.parseDownloadUrl(teamcity("/repository/download/App_Simulator/1/a.zip")))
    }

    private fun teamcity(path: String) = teamCity.url(path)

    // MockWebServers share the host name, so tests tell them apart by port.
    private fun AllowedHostsPolicy.portBound(port: Int) = ArtifactUrlPolicy { url ->
        check(url)
        if (url.port != port) throw AgentException(AgentErrorCode.ArtifactSourceNotAllowed, "port ${url.port}")
    }
}
