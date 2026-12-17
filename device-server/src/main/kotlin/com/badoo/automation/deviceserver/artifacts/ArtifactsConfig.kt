package com.badoo.automation.deviceserver.artifacts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/** `artifacts` block of the server config: URL download allowlist and limits, TeamCity source and host cache. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ArtifactsConfig(
    /** Hosts for app archive URLs, `host` or `host:port`. Absent: any http(s) host; empty: none. */
    @JsonProperty("allowed_hosts")
    val allowedHosts: List<String>? = null,

    /** URL path prefixes, e.g. `/repository/download/<build configuration id>`. Empty: any path. */
    @JsonProperty("allowed_path_prefixes")
    val allowedPathPrefixes: List<String> = emptyList(),

    @JsonProperty("max_download_bytes")
    val maxDownloadBytes: Long = 5L * GIB,

    @JsonProperty("max_extracted_bytes")
    val maxExtractedBytes: Long = 20L * GIB,

    @JsonProperty("cache_path") val cachePath: String? = null,
    @JsonProperty("cache_max_gb") val cacheMaxGb: Long = 50,
    @JsonProperty("max_artifact_mb") val maxArtifactMb: Long = 5120,
    @JsonProperty("max_upload_mb") val maxUploadMb: Long = 500,
    val teamcity: TeamCityConfig? = null
) {
    private companion object {
        const val GIB = 1024L * 1024L * 1024L
    }
}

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
