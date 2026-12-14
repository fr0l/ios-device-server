package com.badoo.automation.deviceserver.auth

import com.badoo.automation.deviceserver.JsonMapper
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Base64

/**
 * Principals keyed by the SHA-256 of their bearer token, read from a 0600 JSON file. The file is read again when its
 * modification time changes, so tokens rotate without a restart; an invalid new version keeps the previous set.
 */
class TokenStore(private val file: File, private val defaultLeaseQuota: Int) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)

    @Volatile
    private var snapshot: Snapshot = load()

    private class Snapshot(val modifiedAt: Long, val principals: Map<String, AuthPrincipal>)

    /** The token as sent, or base64-decoded: the Ruby client sends `Bearer base64(token)`. */
    fun principalFor(token: String): AuthPrincipal? {
        reloadIfChanged()
        val principals = snapshot.principals
        return principals[sha256Hex(token)] ?: base64Decoded(token)?.let { principals[sha256Hex(it)] }
    }

    private fun base64Decoded(token: String): String? =
        try {
            String(Base64.getDecoder().decode(token), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            null
        }

    @Volatile
    private var failedModifiedAt: Long? = null

    private fun reloadIfChanged() {
        val modifiedAt = file.lastModified()
        if (modifiedAt == snapshot.modifiedAt || modifiedAt == failedModifiedAt) return
        synchronized(this) {
            if (modifiedAt == snapshot.modifiedAt || modifiedAt == failedModifiedAt) return
            try {
                snapshot = load()
                failedModifiedAt = null
                logger.info("Reloaded ${snapshot.principals.size} principals from ${file.path}")
            } catch (e: RuntimeException) {
                // Not retried until the file changes again, so a broken file costs one read, not one per request
                failedModifiedAt = modifiedAt
                logger.error("Keeping the previous tokens: ${file.path} is invalid. ${e.message}")
            }
        }
    }

    private fun load(): Snapshot {
        val modifiedAt = file.lastModified()
        check(file.isFile) { "Tokens file ${file.path} not found" }
        val permissions = Files.getPosixFilePermissions(file.toPath())
        check(permissions.none { it in GROUP_OR_OTHERS }) {
            "Tokens file ${file.path} must be readable by its owner only (chmod 0600)"
        }

        val dto = try {
            JsonMapper().fromJson<TokensFileDto>(file.readText())
        } catch (e: Exception) {
            throw IllegalStateException("Tokens file ${file.path} is not valid JSON: ${e.message}", e)
        }

        val principals = dto.principals.map(::toPrincipal)
        check(principals.map { it.name }.toSet().size == principals.size) { "Tokens file has duplicate names" }
        val byHash = dto.principals.zip(principals).flatMap { (entry, principal) ->
            entry.tokenSha256.map { it.lowercase() to principal }
        }
        check(byHash.map { it.first }.toSet().size == byHash.size) { "Tokens file has duplicate token hashes" }
        return Snapshot(modifiedAt, byHash.toMap())
    }

    private fun toPrincipal(entry: TokenEntryDto): AuthPrincipal {
        check(entry.name.isNotBlank() && entry.name != AuthPrincipal.ANONYMOUS_NAME) {
            "Principal name \"${entry.name}\" is empty or reserved"
        }
        check(entry.tokenSha256.isNotEmpty() && entry.tokenSha256.all(SHA256_HEX::matches)) {
            "Principal \"${entry.name}\": token_sha256 is not 64 hex digits"
        }
        check(entry.leaseQuota == null || entry.leaseQuota >= 0) { "Principal \"${entry.name}\": negative lease_quota" }
        val scopes = try {
            entry.scopes.map(Scope::parse).toSet()
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("Principal \"${entry.name}\": ${e.message}", e)
        }
        return AuthPrincipal(entry.name, scopes, entry.leaseQuota ?: defaultLeaseQuota)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TokensFileDto(val principals: List<TokenEntryDto> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TokenEntryDto(
        val name: String,
        /** One hash, or several so that an old and a new token overlap during rotation. */
        @JsonProperty("token_sha256")
        @JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
        val tokenSha256: List<String>,
        val scopes: List<String> = emptyList(),
        @JsonProperty("lease_quota") val leaseQuota: Int? = null
    )

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
        private val GROUP_OR_OTHERS = setOf(
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE
        )

        internal fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHexString()
    }
}
