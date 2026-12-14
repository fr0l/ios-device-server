package com.badoo.automation.deviceserver.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertFailsWith

class TokenStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun tokensFile(json: String, permissions: String = "rw-------"): File {
        val file = tmp.newFile("tokens.json")
        file.writeText(json)
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permissions))
        return file
    }

    private fun entry(name: String, token: String, scopes: String, quota: String = "") =
        """{"name":"$name","token_sha256":"${TokenStore.sha256Hex(token)}","scopes":[$scopes]$quota}"""

    @Test
    fun resolvesPrincipalByTokenHash() {
        val file = tokensFile("""{"principals":[${entry("ci", "secret-1", "\"lease\",\"tests\"", ",\"lease_quota\":9")}]}""")

        val principal = TokenStore(file, defaultLeaseQuota = 3).principalFor("secret-1")

        assertEquals(AuthPrincipal("ci", setOf(Scope.LEASE, Scope.TESTS), 9), principal)
    }

    @Test
    fun severalHashesOfOnePrincipalOverlapDuringRotation() {
        val hashes = listOf("old", "new").joinToString(",") { "\"${TokenStore.sha256Hex(it)}\"" }
        val file = tokensFile("""{"principals":[{"name":"ci","token_sha256":[$hashes],"scopes":["lease"]}]}""")
        val store = TokenStore(file, 3)

        assertEquals("ci", store.principalFor("old")?.name)
        assertEquals("ci", store.principalFor("new")?.name)
    }

    @Test
    fun appliesDefaultQuota() {
        val file = tokensFile("""{"principals":[${entry("agent", "secret-2", "\"lease\"")}]}""")

        assertEquals(3, TokenStore(file, defaultLeaseQuota = 3).principalFor("secret-2")?.leaseQuota)
    }

    @Test
    fun matchesBase64EncodedTokenOfRubyClient() {
        val file = tokensFile("""{"principals":[${entry("ci", "secret-1", "\"lease\"")}]}""")
        val encoded = java.util.Base64.getEncoder().encodeToString("secret-1".toByteArray())

        assertEquals("ci", TokenStore(file, 3).principalFor(encoded)?.name)
    }

    @Test
    fun unknownTokenIsNull() {
        val file = tokensFile("""{"principals":[${entry("agent", "secret-2", "\"lease\"")}]}""")

        assertNull(TokenStore(file, 3).principalFor("other"))
    }

    @Test
    fun rejectsFileReadableByOthers() {
        val file = tokensFile("""{"principals":[]}""", permissions = "rw-r--r--")

        val error = assertFailsWith<IllegalStateException> { TokenStore(file, 3) }
        assertEquals(true, error.message?.contains("0600"))
    }

    @Test
    fun rejectsUnknownScope() {
        val file = tokensFile("""{"principals":[${entry("a", "t", "\"root\"")}]}""")

        assertFailsWith<IllegalStateException> { TokenStore(file, 3) }
    }

    @Test
    fun rejectsDuplicateNamesAndReservedName() {
        val duplicate = tokensFile("""{"principals":[${entry("a", "t1", "\"lease\"")},${entry("a", "t2", "\"lease\"")}]}""")
        assertFailsWith<IllegalStateException> { TokenStore(duplicate, 3) }

        duplicate.delete()
        val reserved = tokensFile("""{"principals":[${entry(AuthPrincipal.ANONYMOUS_NAME, "t1", "\"lease\"")}]}""")
        assertFailsWith<IllegalStateException> { TokenStore(reserved, 3) }
    }

    @Test
    fun rejectsMalformedHash() {
        val file = tokensFile("""{"principals":[{"name":"a","token_sha256":"abc","scopes":["lease"]}]}""")

        assertFailsWith<IllegalStateException> { TokenStore(file, 3) }
    }

    @Test
    fun reloadsChangedFileAndKeepsOldSetOnInvalidChange() {
        val file = tokensFile("""{"principals":[${entry("a", "old", "\"lease\"")}]}""")
        val store = TokenStore(file, 3)

        file.writeText("""{"principals":[${entry("a", "new", "\"lease\"")}]}""")
        file.setLastModified(file.lastModified() + 2_000)
        assertNull(store.principalFor("old"))
        assertEquals("a", store.principalFor("new")?.name)

        file.writeText("not json")
        file.setLastModified(file.lastModified() + 2_000)
        assertEquals("a", store.principalFor("new")?.name)
    }
}
