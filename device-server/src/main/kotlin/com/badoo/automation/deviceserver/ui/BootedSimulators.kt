package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.simctl.SimCtlException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration

data class BootedSimulator(val udid: String, val name: String, val os: String)

/** Every booted simulator on the host, managed by the server or not. */
class BootedSimulators(private val shell: IShellCommand) {
    fun list(): List<BootedSimulator> {
        val result = shell.exec(listOf("/usr/bin/xcrun", "simctl", "list", "devices", "booted", "-j"), timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("simctl list failed: ${result.stdErr.trim()}")
        return parse(result.stdOut)
    }

    internal fun parse(json: String): List<BootedSimulator> {
        val devices = mapper.readTree(json).path("devices")
        return devices.properties().flatMap { (runtime, list) ->
            list.filter { it.path("state").asText() == "Booted" }.map {
                BootedSimulator(it.path("udid").asText(), it.path("name").asText(), osOf(runtime))
            }
        }
    }

    // com.apple.CoreSimulator.SimRuntime.iOS-26-5 -> iOS 26.5
    private fun osOf(runtime: String): String {
        val (platform, version) = runtime.substringAfterLast('.').split('-', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        return "$platform ${version.replace('-', '.')}".trim()
    }

    private companion object {
        val mapper = jacksonObjectMapper()
        val TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
