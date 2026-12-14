package com.badoo.automation.deviceserver.agent.apps

import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.artifacts.AppSource
import com.badoo.automation.deviceserver.artifacts.ArtifactService
import com.badoo.automation.deviceserver.artifacts.InstallableApp
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import java.time.Duration

@JsonInclude(JsonInclude.Include.NON_NULL)
data class InstallResult(
    @get:JsonUnwrapped val app: InstallableApp,
    @get:JsonProperty("install_ms") val installMs: Long,
    val launch: AppService.LaunchResult? = null
)

/** Fetch from the artifact cache, `simctl install`, then an optional launch of the installed app. */
class AppInstallFlow(
    private val artifacts: ArtifactService,
    private val apps: AppService,
    private val nanoTime: () -> Long = System::nanoTime
) {
    fun install(target: LeaseTarget, source: AppSource, launch: AppService.LaunchRequest?): InstallResult {
        val started = nanoTime()
        val app = artifacts.fetch(source)
        apps.install(target, app.appDir)
        val installMs = Duration.ofNanos(nanoTime() - started).toMillis()
        val launched = launch?.let { apps.launch(target, it.copy(bundleId = it.bundleId ?: app.bundleId)) }
        return InstallResult(app, installMs, launched)
    }
}
