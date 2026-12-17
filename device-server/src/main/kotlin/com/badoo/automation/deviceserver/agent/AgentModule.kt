package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.ApplicationConfiguration
import com.badoo.automation.deviceserver.agent.apps.AppInstallFlow
import com.badoo.automation.deviceserver.agent.apps.AppService
import com.badoo.automation.deviceserver.agent.apps.LeaseProvisioner
import com.badoo.automation.deviceserver.agent.driver.DeviceAgentDriver
import com.badoo.automation.deviceserver.agent.driver.InteractionService
import com.badoo.automation.deviceserver.agent.observe.ArtifactStore
import com.badoo.automation.deviceserver.agent.observe.CrashReports
import com.badoo.automation.deviceserver.agent.observe.LogReader
import com.badoo.automation.deviceserver.agent.observe.ScreenshotService
import com.badoo.automation.deviceserver.agent.observe.VideoRecordings
import com.badoo.automation.deviceserver.artifacts.AllowedHostsPolicy
import com.badoo.automation.deviceserver.artifacts.AppArchiveExtractor
import com.badoo.automation.deviceserver.artifacts.ArtifactCache
import com.badoo.automation.deviceserver.artifacts.ArtifactService
import com.badoo.automation.deviceserver.artifacts.ArtifactUrlPolicy
import com.badoo.automation.deviceserver.artifacts.ArtifactsConfig
import com.badoo.automation.deviceserver.artifacts.TeamCityClient
import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.host.management.DeviceManager
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import com.badoo.automation.deviceserver.util.NetworkUtils
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Services of the agent API, wired from the server config. */
class AgentModule(
    val screenshots: ScreenshotService,
    val recordings: VideoRecordings,
    val logs: LogReader,
    val crashes: CrashReports,
    val apps: AppService,
    val artifacts: ArtifactService,
    val installFlow: AppInstallFlow,
    val interaction: InteractionService,
    val store: ArtifactStore,
    val provisioner: LeaseProvisioner,
    val targets: (String) -> LeaseTarget
) {
    companion object {
        private val logger = LoggerFactory.getLogger(AgentModule::class.java.simpleName)
        private const val TOKEN_ENV = "TEAMCITY_TOKEN"
        private const val MB = 1024L * 1024
        private const val GB = 1024L * MB

        fun create(
            config: ArtifactsConfig,
            appConfig: ApplicationConfiguration,
            deviceManager: DeviceManager,
            shell: IShellCommand,
            // Replaceable by the auth layer's allowlist; defaults to the configured TeamCity host only.
            urlPolicy: ArtifactUrlPolicy? = null,
            clock: Clock = Clock.systemUTC()
        ): AgentModule {
            val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "agent-api").apply { isDaemon = true }
            }
            val store = ArtifactStore(appConfig.agentArtifactsPath, Duration.ofDays(3), clock)
            scheduler.scheduleAtFixedRate({
                runCatching { store.sweep() }.onFailure { logger.warn("Agent artifact sweep failed", it) }
            }, 1, 60, TimeUnit.MINUTES)

            val crashes = CrashReports(CrashReports.hostReportsDir(appConfig.homeDirectory), clock)
            val apps = AppService(shell, crashes)
            val teamCity = config.teamcity?.let { tc ->
                val policy = urlPolicy ?: AllowedHostsPolicy(listOf(tc.url.toHttpUrl().host))
                val warned = AtomicBoolean()
                TeamCityClient(tc.url, token = { teamCityToken(tc.tokenFile, warned) }, policy = policy)
            }
            val maxArtifactBytes = config.maxArtifactMb * MB
            val extractor = AppArchiveExtractor(shell, maxExpandedBytes = maxArtifactBytes * 4)
            val cache = ArtifactCache(config.cachePath?.let(::File) ?: appConfig.artifactCachePath, config.cacheMaxGb * GB, clock)
            val maxUploadBytes = config.maxUploadMb * MB
            val uploadExtractor = AppArchiveExtractor(shell, maxExpandedBytes = maxUploadBytes * 4)
            val artifacts = ArtifactService(
                config.teamcity, teamCity, cache, extractor::extract, maxArtifactBytes, maxUploadBytes, uploadExtractor::extract
            )
            val installFlow = AppInstallFlow(artifacts, apps)
            val targets: (String) -> LeaseTarget = { ref ->
                val backing = deviceManager.leaseBacking(ref)
                // The driver listens on the clone's private port; the server reaches it over the loopback.
                LeaseTarget(ref, backing.simulator.udid, URI("http://${NetworkUtils.LOOPBACK}:${backing.privatePorts.wdaPort}/"))
            }
            val driverHttp = OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(90))
                .build()

            return AgentModule(
                screenshots = ScreenshotService(shell, store),
                recordings = VideoRecordings(shell, store, clock, scheduler),
                logs = LogReader(shell),
                crashes = crashes,
                apps = apps,
                artifacts = artifacts,
                installFlow = installFlow,
                interaction = InteractionService({ DeviceAgentDriver(it.driverEndpoint, driverHttp) }),
                store = store,
                provisioner = LeaseProvisioner(
                    targets, deviceManager::getDeviceState,
                    { ref -> deviceManager.deleteReleaseDevice(ref, "app provisioning failed") },
                    installFlow, apps
                ),
                targets = targets
            )
        }

        private fun teamCityToken(tokenFile: String?, warned: AtomicBoolean): String? =
            System.getenv(TOKEN_ENV)?.trim()?.takeIf { it.isNotEmpty() }
                ?: tokenFile?.let(::File)?.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: null.also {
                    if (warned.compareAndSet(false, true)) logger.warn("No TeamCity token: set $TOKEN_ENV or artifacts.teamcity.token_file")
                }
    }
}
