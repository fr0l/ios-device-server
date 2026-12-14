package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import java.net.URI

/** Decides which URLs the server may fetch artifacts from; checked on every request, redirects included. */
fun interface ArtifactUrlPolicy {
    /** Throws [AgentException] with [AgentErrorCode.ArtifactSourceNotAllowed] when [url] is not allowed. */
    fun check(url: URI)
}

/** Allows http(s) on the listed hosts only. */
class AllowedHostsPolicy(hosts: Collection<String>) : ArtifactUrlPolicy {
    private val hosts = hosts.map { it.lowercase() }.toSet()

    override fun check(url: URI) {
        val scheme = url.scheme?.lowercase()
        val host = url.host?.lowercase()
        if ((scheme != "https" && scheme != "http") || host == null || host !in hosts) {
            throw AgentException(
                AgentErrorCode.ArtifactSourceNotAllowed,
                "Artifacts may come only from ${hosts.sorted().joinToString()}; refused $scheme://$host"
            )
        }
    }
}
