package com.badoo.automation.deviceserver.agent.apps

import com.badoo.automation.deviceserver.JsonMapper
import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.artifacts.AppSource
import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceDTO
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.data.DeviceState
import com.badoo.automation.deviceserver.data.SimulatorStatusDTO
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import java.time.Duration

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ProvisionedLease(
    @get:JsonUnwrapped val device: DeviceDTO,
    val app: InstallResult?,
    val launch: AppService.LaunchResult?
)

/**
 * `POST /devices` with optional `app` and `launch`: one call yields a lease with the app installed and running.
 * A lease whose install or launch fails is released, so the caller never holds a half-ready one.
 */
class LeaseProvisioner(
    private val targets: (DeviceRef) -> LeaseTarget,
    private val state: (DeviceRef) -> SimulatorStatusDTO,
    private val release: (DeviceRef) -> Unit,
    private val installFlow: AppInstallFlow,
    private val apps: AppService,
    private val bootTimeout: Duration = Duration.ofMinutes(5),
    private val sleep: (millis: Long) -> Unit = Thread::sleep
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val mapper = JsonMapper()

    fun create(body: JsonNode, create: (DesiredCapabilities) -> DeviceDTO): Any {
        val caps: DesiredCapabilities = mapper.fromJson(body)
        val source = body.get("app")?.takeUnless { it.isNull }?.let { parse<AppSource>(it, "app") }
        val launch = body.get("launch")?.takeUnless { it.isNull }?.let { parse<AppService.LaunchRequest>(it, "launch") }
        if (source == null && launch == null) return create(caps)
        if (source == null && launch?.bundleId == null) invalidArgument("launch.bundle_id is required without app")

        val device = create(caps)
        try {
            waitUntilCreated(device.ref)
            val target = targets(device.ref)
            val installed = source?.let { installFlow.install(target, it, launch) }
            val launched = installed?.launch ?: launch?.let { apps.launch(target, it) }
            return ProvisionedLease(device, installed?.copy(launch = null), launched)
        } catch (e: Throwable) {
            logger.warn("Releasing ${device.ref}: app provisioning failed: ${e.message}")
            runCatching { release(device.ref) }.onFailure { logger.error("Release of ${device.ref} failed", it) }
            throw e
        }
    }

    private fun waitUntilCreated(ref: DeviceRef) {
        val deadline = System.nanoTime() + bootTimeout.toNanos()
        while (true) {
            val status = state(ref)
            when (status.state) {
                DeviceState.CREATED.value -> return
                DeviceState.FAILED.value -> throw AgentException(
                    AgentErrorCode.Conflict, "Simulator of $ref failed to boot: ${status.lastError?.message}"
                )
            }
            if (System.nanoTime() > deadline) throw AgentException(AgentErrorCode.Timeout, "Simulator of $ref did not boot in ${bootTimeout.toMinutes()} min")
            sleep(POLL_MS)
        }
    }

    private inline fun <reified T> parse(node: JsonNode, field: String): T = try {
        mapper.fromJson(node)
    } catch (e: Exception) {
        invalidArgument("Invalid $field: ${e.message?.lineSequence()?.first()}")
    }

    private companion object {
        const val POLL_MS = 1000L
    }
}
