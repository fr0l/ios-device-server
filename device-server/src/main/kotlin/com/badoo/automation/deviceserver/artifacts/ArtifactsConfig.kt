package com.badoo.automation.deviceserver.artifacts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/** `artifacts` block of the server config: TeamCity source, allowlist and host cache limits. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ArtifactsConfig(
    @JsonProperty("cache_path") val cachePath: String? = null,
    @JsonProperty("cache_max_gb") val cacheMaxGb: Long = 50,
    @JsonProperty("max_artifact_mb") val maxArtifactMb: Long = 5120,
    val teamcity: TeamCityConfig? = null
)

/** The token is read from `TEAMCITY_TOKEN` or [tokenFile], never from this config. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class TeamCityConfig(
    val url: String,
    @JsonProperty("token_file") val tokenFile: String? = null,
    /** Allowlist: build configuration id → how to find its simulator app archive. Empty allows nothing. */
    @JsonProperty("build_types") val buildTypes: Map<String, BuildTypeConfig> = emptyMap()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class BuildTypeConfig(
    @JsonProperty("app_pattern") val appPattern: String = DEFAULT_APP_PATTERN
) {
    companion object {
        const val DEFAULT_APP_PATTERN = "*iphonesimulator*.zip"
    }
}
