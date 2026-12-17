package com.badoo.automation.deviceserver

import com.badoo.automation.deviceserver.health.HealthReport
import com.badoo.automation.deviceserver.ui.BootedSimulators
import com.badoo.automation.deviceserver.ui.ThumbnailCache
import com.badoo.automation.deviceserver.ui.UiController
import com.badoo.automation.deviceserver.ui.uiRoutes
import com.badoo.automation.deviceserver.agent.AgentModule
import com.badoo.automation.deviceserver.agent.agentArtifactRoutes
import com.badoo.automation.deviceserver.agent.agentLeaseRoutes
import com.badoo.automation.deviceserver.audit.AuditLog
import com.badoo.automation.deviceserver.audit.auditDetail
import com.badoo.automation.deviceserver.audit.redactUrl
import com.badoo.automation.deviceserver.auth.AuthConfig
import com.badoo.automation.deviceserver.auth.AuthPrincipal
import com.badoo.automation.deviceserver.auth.Authenticator
import com.badoo.automation.deviceserver.auth.BearerAuthentication
import com.badoo.automation.deviceserver.auth.LeaseOwnership
import com.badoo.automation.deviceserver.auth.RequireScope
import com.badoo.automation.deviceserver.auth.Scope
import com.badoo.automation.deviceserver.auth.TokenStore
import com.badoo.automation.deviceserver.auth.authPrincipal
import com.badoo.automation.deviceserver.auth.requireScope
import com.badoo.automation.deviceserver.controllers.DevicesController
import com.badoo.automation.deviceserver.controllers.PoolController
import com.badoo.automation.deviceserver.controllers.SpeedTest
import com.badoo.automation.deviceserver.controllers.speedTest
import com.badoo.automation.deviceserver.controllers.StatusController
import com.badoo.automation.deviceserver.data.*
import com.badoo.automation.deviceserver.health.HealthService
import com.badoo.automation.deviceserver.health.HostProbes
import com.badoo.automation.deviceserver.health.HostResourcesSampler
import com.badoo.automation.deviceserver.host.HostFactory
import com.badoo.automation.deviceserver.host.Remote
import com.badoo.automation.deviceserver.host.management.DeviceManager
import com.badoo.automation.deviceserver.metrics.DeviceServerMetrics
import com.badoo.automation.deviceserver.host.management.errors.DeviceCreationException
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.management.errors.NoAliveNodesException
import com.badoo.automation.deviceserver.host.management.errors.OverCapacityException
import com.badoo.automation.deviceserver.util.NetworkUtils
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.jvm.javaio.*
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import kotlin.system.exitProcess

private fun jsonContent(call: ApplicationCall): JsonNode {
    val json = call.request.receiveChannel().toInputStream()
    return JsonMapper().readTree(json)
}

private inline fun <reified T> jsonContent(call: ApplicationCall): T {
    return JsonMapper().fromJson(call.request.receiveChannel().toInputStream())
}

private fun param(call: ApplicationCall, s: String): String {
    return call.parameters[s] ?: throw Exception("Parameter $s missing from ${call.request.uri}")
}

private fun paramInt(call: ApplicationCall, s: String): Int {
    try {
        return param(call, s).toInt()
    } catch (e: NumberFormatException) {
        throw Exception("Parameter $s was not an integer in ${call.request.uri}")
    }
}

private val appConfiguration = ApplicationConfiguration()

private fun serverConfig(): DeviceServerConfig {
    if (appConfiguration.deviceServerConfigPath.isEmpty()) {
        val defaultConfig = DeviceServerConfig(simulators = SimulatorsConfig())
        logger.info("Using default config: $defaultConfig")
        return defaultConfig
    }

    val configFile = File(appConfiguration.deviceServerConfigPath)

    if (!configFile.exists()) {
        val msg = "Config file ${configFile.path} not found"
        logger.error(msg)
        throw RuntimeException(msg)
    }

    logger.info("Using config file: ${configFile.path}")
    return JsonMapper().fromJson(configFile.readText())
}

private val logger = LoggerFactory.getLogger(DevicesController::class.java.simpleName)

private fun authenticator(config: AuthConfig?): Authenticator {
    if (config == null) {
        logger.warn("No \"auth\" config: every request runs as \"${AuthPrincipal.ANONYMOUS_NAME}\" with every scope")
        return Authenticator(AuthConfig.LEGACY, null)
    }
    if (!config.required) {
        logger.warn("auth.required is false: requests without a valid token run as \"${AuthPrincipal.ANONYMOUS_NAME}\" with ${config.anonymousScopes}")
    }
    val tokenStore = config.tokensFile?.let { TokenStore(File(it), config.defaultLeaseQuota) }
    return Authenticator(config, tokenStore)
}

private suspend fun shutDown(call: ApplicationCall) {
    call.respond(HttpStatusCode.OK, "Shutting down server...")
    Thread.sleep(2000) // Give time to respond
    exitProcess(0)
}

@Suppress("unused")
fun Application.module() {
    val config = serverConfig()
    val authenticator = authenticator(config.auth)
    if (config.artifacts.allowedHosts == null) {
        logger.warn("artifacts.allowed_hosts is not set: app archives may be downloaded from any http(s) host")
    }
    val startTime = System.nanoTime()

    val appConfiguration = ApplicationConfiguration()
    val hostFactory = HostFactory(appConfiguration = appConfiguration)
    val deviceManager = DeviceManager(config, appConfiguration, hostFactory)
    deviceManager.setup()
    val devicesController = DevicesController(deviceManager)
    val statusController = StatusController(deviceManager)
    val poolController = PoolController(deviceManager)
    val agent = AgentModule.create(config.artifacts, appConfiguration, deviceManager, Remote.getLocalCommandExecutor())
    val hostProbes = HostProbes(
        config = config.health,
        volumes = mapOf(
            "simulators" to File(appConfiguration.homeDirectory, "Library/Developer/CoreSimulator/Devices"),
            "derived_data" to File(appConfiguration.homeDirectory, "Library/Developer/Xcode/DerivedData"),
            "tmp" to appConfiguration.tempFolder
        ),
        isDeviceManagerReady = deviceManager::isReady,
        simulatorUsage = deviceManager::simulatorUsage
    )
    val healthService = HealthService(
        heavyProbes = hostProbes.heavy(),
        cheapProbes = hostProbes.cheap(),
        refreshInterval = Duration.ofSeconds(config.health.refreshSeconds),
        probeTimeout = HostProbes.PROBE_TIMEOUT
    ).apply { start() }
    val speedTest = SpeedTest()
    val hostResources = HostResourcesSampler()
    val localShell = Remote.getLocalCommandExecutor()
    val bootedSimulators = BootedSimulators(localShell)
    val uiController = UiController(
        booted = bootedSimulators::list,
        poolClones = deviceManager::poolClones,
        memoryByUdid = { memoryByUdid(healthService.report()) }
    )
    val thumbnails = ThumbnailCache(localShell, File(appConfiguration.tempFolder, "ui-thumbnails")).apply { start() }
    monitor.subscribe(ApplicationStopped) { thumbnails.close() }
    DeviceServerMetrics.shared.runningSimulators = { deviceManager.simulatorUsage().first }

    install(DefaultHeaders)
    install(CallLogging) {
        // Colours load jansi's native library, which the native image cannot; the logs go to files anyway
        disableDefaultColors()
    }
    install(ContentNegotiation) {
        jackson {
            configure(SerializationFeature.INDENT_OUTPUT, true)
            registerModule(JavaTimeModule())
        }
    }

    install(BearerAuthentication) { this.authenticator = authenticator }
    install(AuditLog)

    install(IgnoreTrailingSlash)

    logger.info("Server: Installing routing...")
    install(RoutingRoot) {
        post("quitquitquit") {
            call.requireScope(Scope.ADMIN)
            shutDown(call)
        }
        get("quitquitquit") {
            call.requireScope(Scope.ADMIN)
            logger.warn("GET /quitquitquit is deprecated, use POST")
            shutDown(call)
        }
        get {
            val toDoRoutes: Route? = null
            call.respondText(statusController.welcomeMessage(toDoRoutes), ContentType.Text.Html)
        }
        route("status") {
            get {
                val code = if (deviceManager.isReady()) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                call.respond(code, statusController.getServerStatus(startTime))
            }
            get("config") {
                call.requireScope(Scope.ADMIN)
                call.respond(config)
            }
            // Always 200: the verdict is in the body, so a failing host still reports why.
            get("health") {
                call.respond(healthService.report())
            }
            get("health/metrics") {
                call.respondText(healthService.prometheus() + DeviceServerMetrics.shared.render(), ContentType.parse("text/plain; version=0.0.4"))
            }
            // Measured on every request (microseconds, no system utility), unlike the cached /status/health
            get("resources") {
                call.respond(hostResources.read())
            }
            speedTest(speedTest)
        }

        poolRoutes(poolController)
        uiRoutes(uiController, thumbnails)
        route("artifacts") {
            install(RequireScope) { scope = Scope.LEASE }
            agentArtifactRoutes(agent)
        }

        route("devices") {
            install(RequireScope) { scope = Scope.LEASE }
            get {
                call.respond(devicesController.getDeviceRefs(call.authPrincipal()))
            }
            post {
                val principal = call.authPrincipal()
                // Optional "app" and "launch" install and start an app on the new lease in the same call
                call.respond(agent.provisioner.create(jsonContent(call)) { caps ->
                    devicesController.createDevice(caps, principal).also { call.auditDetail(LogMarkers.DEVICE_REF, it.ref) }
                })
            }
            delete {
                call.respond(devicesController.releaseDevices(call.authPrincipal()))
            }
            post("deploy_app") {
                call.requireScope(Scope.ADMIN)
                val appBundle = jsonContent<AppBundleDeployDto>(call)
                call.auditDetail("app_url", redactUrl(appBundle.appUrl))
                val deployed = devicesController.deployApplication(appBundle)
                deployed["sha256"]?.let { call.auditDetail("artifact_sha256", it) }
                call.respond(deployed)
            }
            post("reset_app_bundle_cache") {
                call.requireScope(Scope.ADMIN)
                call.respond(devicesController.resetAppBundleCache())
            }
            post("-/capacity") {
                call.respond(devicesController.getTotalCapacity(jsonContent<DesiredCapabilities>(call)))
            }
            route("{ref}") {
                install(LeaseOwnership) { ownerOf = devicesController::leaseOwner }
                agentLeaseRoutes(agent)
                get {
                    val device: DeviceDTO = devicesController.getDeviceContactDetails(param(call, "ref"))
                    call.respond(device)
                }
                post {
                    call.respond(devicesController.controlDevice(param(call, "ref"), jsonContent(call)))
                }
                delete {
                    call.respond(devicesController.deleteReleaseDevice(param(call, "ref")))
                }
                delete("force") {
                    call.requireScope(Scope.ADMIN)
                    call.respond(devicesController.deleteReleaseDeviceWitForce(param(call, "ref")))
                }
                post("push_notification") {
                    val notification = jsonContent<PushNotificationDto>(call)
                    call.respond(devicesController.sendPushNotification(param(call, "ref"), notification.bundleId, notification.notificationContent))
                }
                post("pasteboard") {
                    val pasteboard = jsonContent<PasteboardDto>(call)
                    call.respond(devicesController.sendPasteboard(param(call, "ref"), pasteboard.pasteboardContent))
                }
                post("permissions") {
                    call.respond(devicesController.setPermissions(param(call, "ref"), jsonContent(call)))
                }
                get("endpoint/{port}") {
                    call.respond(devicesController.getEndpointFor(param(call, "ref"), paramInt(call, "port")))
                }
                route("crashes") {
                    get {
                        val pastMinutes = call.request.queryParameters["pastMinutes"]?.toLong()
                        call.respond(devicesController.crashLogs(param(call, "ref"), pastMinutes))
                    }
                    get("app") {
                        val appName: String? = call.request.queryParameters["appName"]
                        call.respond(devicesController.crashLogs(param(call, "ref"), appName))
                    }
                    delete {
                        val rv = devicesController.deleteCrashLogs(param(call, "ref"))
                        call.respond(mapOf("result" to rv))
                    }
                    get("last") {// this route is going to be deprecated
                        call.respond(devicesController.getLastCrashLog(param(call, "ref")))
                    }
                }
                route("shared_resources") {
                    delete {
                        val deviceRef = param(call, "ref")
                        val path = param(call, "path")
                        call.respond(devicesController.deleteFile(deviceRef, File(path).toPath()))
                    }
                    post {
                        val deviceRef = param(call, "ref")
                        val sharedResource = jsonContent<SharedResourceDto>(call)
                        call.respond(devicesController.pushFile(deviceRef, sharedResource.data, File(sharedResource.path).toPath()))
                    }
                    get {
                        // API(/devices/{ref}/shared_resources?path={file_path}") to get the file from shared resource directory.
                        val deviceRef = param(call, "ref")
                        val path = param(call, "path")
                        val file: File = devicesController.pullFile(deviceRef, File(path).toPath())
                        call.response.header(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${file.name}\"")
                        call.respondFile(file)
                    }
                }
                route("data") {
                    post("pull_file") {
                        val ref = param(call, "ref")
                        val dataPath = jsonContent<DataPath>(call)
                        val file: File = devicesController.pullFile(ref, dataPath)
                        call.response.header(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${file.name}\"")
                        call.respondFile(file)
                    }
                    post("push_file") {
                        val ref = param(call, "ref")
                        val dataPath = jsonContent<FileDto>(call)

                        if (dataPath.bundleId == null) {
                            throw IllegalArgumentException("Bundle id is not set. Have to set 'bundle_id' to aprropriate value.")
                        }

                        call.respond(devicesController.pushFile(ref, dataPath.fileName, dataPath.data, dataPath.bundleId))
                    }
                    post("list_files") {
                        val ref = param(call, "ref")
                        val dataPath = jsonContent<DataPath>(call)
                        call.respond(devicesController.listFiles(ref, dataPath))
                    }

                    delete("{bundleId}") {
                        val ref = param(call, "ref")
                        val bundleId = param(call, "bundleId")
                        call.respond(devicesController.deleteAppData(ref, bundleId))
                    }
                }
                route("app") {
                    delete("{bundleId}") {
                        val ref = param(call, "ref")
                        val bundleId = param(call, "bundleId")
                        call.respond(devicesController.uninstallApplication(ref, bundleId))
                    }
                    post("install") {
                        val ref = param(call, "ref")
                        val appBundle = jsonContent<AppBundleDto>(call)
                        call.auditDetail("app_url", redactUrl(appBundle.appUrl))
                        call.respond(devicesController.installApplication(ref, appBundle))
                    }
                    get("install_status") {
                        val ref = param(call, "ref")
                        call.respond(devicesController.appInstallationStatus(ref))
                    }

                    post("update_plist") {
                        val ref = param(call, "ref")
                        val plistEntries = jsonContent<PlistEntryDTO>(call)
                        call.respond(devicesController.updateApplicationPlist(ref, plistEntries))
                    }
                    get("list") {
                        call.respond(devicesController.listApps(param(call, "ref")))
                    }
                }
                route("media") {
                    get {
                        val ref = param(call, "ref")
                        call.respond(JsonMapper().toJson(MediaDto(devicesController.listMedia(ref))))
                    }
                    delete {
                        val ref = param(call, "ref")
                        call.respond(devicesController.resetMedia(ref))
                    }
                    post {
                        val ref = param(call, "ref")
                        val dataPath = jsonContent<FileDto>(call)
                        call.respond(devicesController.addMedia(ref, dataPath.fileName, dataPath.data))
                    }
                }

                route("media_data") {
                    get {
                        val ref = param(call, "ref")
                        call.respond(JsonMapper().toJson(MediaDto(devicesController.listPhotoData(ref))))
                    }
                }
                route("syslog") {
                    get {
                        val ref = param(call, "ref")
                        val logFile = devicesController.syslog(ref)
                        call.respondFile(logFile)
                    }
                    delete {
                        val ref = param(call, "ref")
                        call.respond(devicesController.syslogDelete(ref))
                    }
                    post("start") {
                        val ref = param(call, "ref")
                        call.respond(devicesController.syslogStart(ref, jsonContent<SysLogCaptureOptions>(call)))
                    }
                    post("stop") {
                        val ref = param(call, "ref")
                        call.respond(devicesController.syslogStop(ref))
                    }
                }
                route("device_agent_log") {
                    get {
                        val ref = param(call, "ref")
                        val logFile = devicesController.instrumentationAgentLog(ref)
                        if (logFile.exists()) {
                            call.respondFile(logFile)
                        } else {
                            call.respond("No instrumentation agent log found for device $ref")
                        }
                    }
                    delete {
                        val ref = param(call, "ref")
                        call.respond(devicesController.deleteInstrumentationAgentLog(ref))
                    }
                }
                route("diagnose/{type}") {
                    get {
                        val ref = param(call, "ref")
                        val type = param(call, "type")
                        call.respond(devicesController.getDiagnostic(ref, type, DiagnosticQuery()))
                    }
                    post {
                        val ref = param(call, "ref")
                        val type = param(call, "type")
                        val query = jsonContent<DiagnosticQuery>(call)
                        call.respond(devicesController.getDiagnostic(ref, type, query))
                    }
                    delete {
                        val ref = param(call, "ref")
                        val type = param(call, "type")
                        call.respond(devicesController.resetDiagnostic(ref, type))
                    }
                }
                route("openurl") {
                    post {
                        val ref = param(call, "ref")
                        val url = jsonContent<UrlDto>(call).url
                        call.respond(devicesController.openUrl(ref, url))
                    }
                }
                route("video") {
                    get {
                        val videoFile: File = devicesController.getVideo(param(call, "ref"))
                        call.response.header(HttpHeaders.ContentType, ContentType.Video.MP4.toString())
                        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${videoFile.name}\"")
                        call.respondFile(videoFile)
                    }
                    get("log") {
                        call.respond(devicesController.getVideoLog(param(call, "ref")))
                    }
                    post {
                        call.respond(devicesController.startStopVideo(param(call, "ref"), jsonContent(call)))
                    }
                    delete {
                        call.respond(devicesController.deleteVideo(param(call, "ref")))
                    }
                }
                route("location") {
                    get("scenarios") {
                        call.respond(devicesController.locationListScenarios(param(call, "ref")))
                    }
                    delete {
                        call.respond(devicesController.locationClear(param(call, "ref")))
                    }
                    post("set") {
                        val location = jsonContent<LocationDto>(call)
                        call.respond(devicesController.locationSet(param(call, "ref"), location.latitude, location.longitude))
                    }
                    post("run") {
                        val scenario = jsonContent<LocationScenarioDto>(call)
                        call.respond(devicesController.locationRunScenario(param(call, "ref"), scenario.scenarioName))
                    }
                    post("start") {
                        val waypoints = jsonContent<LocationWaypointsDto>(call)
                        call.respond(
                            devicesController.locationStartLocationSequence(
                                param(call, "ref"), waypoints.speed, waypoints.distance, waypoints.interval, waypoints.waypoints
                            )
                        )
                    }
                }
                get("state") {
                    call.respond(devicesController.getDeviceState(param(call, "ref")))
                }
                post("environment") {
                    val ref = param(call, "ref")
                    val environmentVariables = jsonContent<Map<String, String>>(call)
                    call.respond(devicesController.setEnvironmentVariables(ref, environmentVariables))
                }
                get("environment/{variableName}") {
                    val ref = param(call, "ref")
                    val variableName = param(call, "variableName")
                    if (variableName.isNullOrEmpty()) {
                        throw IllegalArgumentException("Environment variable name shouldn't be empty")
                    } else {
                        call.respond(devicesController.getEnvironmentVariable(ref, variableName))
                    }
                }
            }
        }
    }

    logger.info("Server: Installing status pages...")
    installStatusPages()

    logger.info("Server: Installation complete. Should be available at ${NetworkUtils.getAddresses()}")
}

@Suppress("UNCHECKED_CAST")
private fun memoryByUdid(report: HealthReport): Map<String, Double> =
    report.checks.firstOrNull { it.name == "simulators_memory_gb" }?.details?.get("by_udid") as? Map<String, Double> ?: emptyMap()
