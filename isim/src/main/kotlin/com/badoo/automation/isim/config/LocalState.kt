package com.badoo.automation.isim.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Remembers the last lease created from a workspace (git worktree), so `--id` can be omitted, and running recordings. */
internal class LocalState(private val file: Path, private val workspace: String) {
    fun lastLease(): String? = read().leases[workspace]

    fun rememberLease(id: String) = update { it.copy(leases = it.leases + (workspace to id)) }

    fun forgetLease(id: String) = update { state ->
        state.copy(
            leases = if (state.leases[workspace] == id) state.leases - workspace else state.leases,
            recordings = state.recordings - id,
        )
    }

    fun lastRecording(leaseId: String): String? = read().recordings[leaseId]

    fun rememberRecording(leaseId: String, recordingId: String) =
        update { it.copy(recordings = it.recordings + (leaseId to recordingId)) }

    // A corrupt file only loses remembered defaults (agents then pass ids explicitly); it never blocks a command.
    private fun read(): StateFile =
        if (file.exists()) runCatching { json.decodeFromString(StateFile.serializer(), file.readText()) }.getOrDefault(StateFile())
        else StateFile()

    // Concurrent CLI runs (several agent sessions, parallel test shards) share the file: lock across processes. File locks
    // belong to the JVM, so threads of one process serialise on a monitor first.
    private fun update(change: (StateFile) -> StateFile) = synchronized(JVM_LOCK) {
        file.parent.createDirectories()
        FileChannel.open(file.resolveSibling("${file.fileName}.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                val tmp = Files.createTempFile(file.parent, "state", ".tmp")
                try {
                    tmp.writeText(json.encodeToString(StateFile.serializer(), change(read())))
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
        }
    }

    @Serializable
    private data class StateFile(
        val leases: Map<String, String> = emptyMap(),
        val recordings: Map<String, String> = emptyMap(),
    )

    companion object {
        fun workspaceOf(dir: Path): String {
            val real = dir.toRealPath()
            return generateSequence(real) { it.parent }.firstOrNull { it.resolve(".git").exists() }?.toString()
                ?: real.toString()
        }

        private val json = Json { ignoreUnknownKeys = true }
        private val JVM_LOCK = Any()
    }
}
