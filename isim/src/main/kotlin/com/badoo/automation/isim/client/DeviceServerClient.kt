package com.badoo.automation.isim.client

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/** Thin facade over the device-server agent REST API (contract v1); bodies stay JSON, tools shape them for agents. */
internal interface DeviceServerClient {
    fun poolStatus(): JsonObject
    fun createLease(request: JsonObject): JsonObject
    fun listLeases(): JsonElement
    fun getLease(id: String): JsonObject
    fun leaseState(id: String): JsonObject
    fun resetLease(id: String): JsonObject
    fun deleteLease(id: String)

    fun resolveArtifacts(buildId: Long): JsonObject
    /** The host's cached app with this sha256, or null when it has none. */
    fun findApp(sha256: String): JsonObject?
    fun uploadApp(sha256: String, archive: Path): JsonObject
    fun installApp(id: String, request: JsonObject): JsonObject
    fun listApps(id: String): JsonElement
    fun launchApp(id: String, request: JsonObject): JsonObject
    fun terminateApp(id: String, bundleId: String): JsonObject
    fun uninstallApp(id: String, bundleId: String): JsonObject
    fun openUrl(id: String, url: String): JsonObject

    fun uiTree(id: String, query: Map<String, String>): String
    fun ui(id: String, action: UiAction, request: JsonObject): JsonObject

    fun screenshot(id: String, format: String, size: String): Screenshot
    fun startRecording(id: String, request: JsonObject): JsonObject
    fun stopRecording(id: String, recordingId: String): JsonObject
    fun download(url: String, target: Path): Long
    fun appLog(id: String, query: Map<String, String>): String
    fun syslog(id: String, query: Map<String, String>): String
    fun crashLogs(id: String, query: Map<String, String>): JsonElement

    fun submitFeedback(request: JsonObject): JsonObject

    fun startTestRun(request: JsonObject): JsonObject
    fun testRun(runId: String): JsonObject
    fun testRunResults(runId: String): JsonObject
    fun cancelTestRun(runId: String): JsonObject
}

internal enum class UiAction(val path: String) {
    TAP("tap"), LONG_PRESS("long_press"), TYPE("type"), SET_VALUE("set_value"), PRESS_KEY("press_key"),
    SWIPE("swipe"), SCROLL("scroll"), WAIT_FOR("wait_for"), PERFORM("perform"),
}

internal class Screenshot(val bytes: ByteArray, val mimeType: String, val artifactUrl: String?)
