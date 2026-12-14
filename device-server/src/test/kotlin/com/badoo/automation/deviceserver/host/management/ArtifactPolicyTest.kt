package com.badoo.automation.deviceserver.host.management

import com.badoo.automation.deviceserver.artifacts.ArtifactsConfig
import org.junit.Test
import java.net.URI
import kotlin.test.assertFailsWith

class ArtifactPolicyTest {
    private val policy = ArtifactPolicy(
        ArtifactsConfig(
            allowedHosts = listOf("ci.example.com", "artifacts.example.com:8111"),
            allowedPathPrefixes = listOf("/repository/download/Project_SimulatorApp")
        )
    )

    private fun url(value: String) = URI(value).toURL()

    @Test
    fun allowsListedHostAndPrefix() {
        policy.check(url("https://ci.example.com/repository/download/Project_SimulatorApp/123:id/App.zip"))
        policy.check(url("http://artifacts.example.com:8111/repository/download/Project_SimulatorApp/1/a.zip"))
        policy.check(url("https://CI.EXAMPLE.COM:443/repository/download/Project_SimulatorApp/1/a.zip"))
    }

    @Test
    fun rejectsOtherHostsPortsAndSchemes() {
        listOf(
            "https://evil.example.com/repository/download/Project_SimulatorApp/1/a.zip",
            "https://ci.example.com:8443/repository/download/Project_SimulatorApp/1/a.zip",
            "https://artifacts.example.com/repository/download/Project_SimulatorApp/1/a.zip",
            "file:///etc/passwd",
            "ftp://ci.example.com/repository/download/Project_SimulatorApp/1/a.zip"
        ).forEach { assertFailsWith<ArtifactRejectedException>(it) { policy.check(url(it)) } }
    }

    @Test
    fun rejectsOtherPathsTraversalAndCredentials() {
        listOf(
            "https://ci.example.com/repository/download/Project_SimulatorAppOther/1/a.zip",
            "https://ci.example.com/repository/download/Project_SimulatorApp/../Secret/a.zip",
            "https://ci.example.com/repository/download/Project_SimulatorApp/%2e%2e/Secret/a.zip",
            "https://ci.example.com/repository/download/Project_SimulatorApp/..%2fSecret/a.zip",
            "https://user:pw@ci.example.com/repository/download/Project_SimulatorApp/1/a.zip"
        ).forEach { assertFailsWith<ArtifactRejectedException>(it) { policy.check(url(it)) } }
    }

    @Test
    fun withoutAllowlistAnyHttpHostIsAllowed() {
        val open = ArtifactPolicy(ArtifactsConfig())

        open.check(url("https://93.184.216.34/a.zip"))
        assertFailsWith<ArtifactRejectedException> { open.check(url("file:///tmp/a.zip")) }
        assertFailsWith<ArtifactRejectedException> { open.check(url("http://127.0.0.1:4567/quitquitquit")) }
        assertFailsWith<ArtifactRejectedException> { open.check(url("http://169.254.169.254/latest/meta-data")) }
    }

    @Test
    fun rootPrefixAllowsAnyPath() {
        ArtifactPolicy(ArtifactsConfig(allowedHosts = listOf("ci.example.com"), allowedPathPrefixes = listOf("/")))
            .check(url("https://ci.example.com/any/a.zip"))
    }

    @Test
    fun emptyAllowlistDeniesEverything() {
        val closed = ArtifactPolicy(ArtifactsConfig(allowedHosts = emptyList()))

        assertFailsWith<ArtifactRejectedException> { closed.check(url("https://ci.example.com/a.zip")) }
    }
}
