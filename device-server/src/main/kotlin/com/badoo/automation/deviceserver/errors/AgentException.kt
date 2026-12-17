package com.badoo.automation.deviceserver.errors

/** Typed error of the agent API; [code] is the stable value clients switch on. */
enum class AgentErrorCode(val code: String, val httpStatus: Int) {
    NotFound("not_found", 404),
    Conflict("conflict", 409),
    DriverUnavailable("driver_unavailable", 503),
    DriverError("driver_error", 502),
    SelectorNotFound("selector_not_found", 404),
    Timeout("timeout", 504),
    InvalidArgument("invalid_argument", 422),
    UnsupportedKey("unsupported_key", 422),
    ArtifactSourceNotAllowed("artifact_source_not_allowed", 403),
    ArtifactNotFound("artifact_not_found", 404),
    ArtifactChecksumMismatch("artifact_checksum_mismatch", 422),
    NotSimulatorBuild("not_simulator_build", 422),
    ArtifactTooLarge("artifact_too_large", 413),
    TeamCityUnavailable("teamcity_unavailable", 502),
    Busy("busy", 503),
    AppNotInstalled("app_not_installed", 404),
    LaunchFailed("launch_failed", 409)
}

class AgentException(
    val errorCode: AgentErrorCode,
    message: String,
    val details: Map<String, Any?> = emptyMap(),
    cause: Throwable? = null
) : RuntimeException(message, cause)

fun invalidArgument(message: String): Nothing = throw AgentException(AgentErrorCode.InvalidArgument, message)
