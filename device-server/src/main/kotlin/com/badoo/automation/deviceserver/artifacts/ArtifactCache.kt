package com.badoo.automation.deviceserver.artifacts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException

/** An extracted app in the cache. */
data class CachedApp(val sha256: String, val size: Long, val appDir: File, val metadata: AppMetadata)

/**
 * Content-addressed host cache: `blobs/<sha256>/` holds the archive, the extracted app and its metadata; `index.json`
 * maps source keys (TeamCity build+path) to sha256. Loads of one key run once; LRU eviction keeps it under [maxBytes].
 */
class ArtifactCache(
    private val root: File,
    private val maxBytes: Long,
    private val clock: Clock,
    private val minAge: Duration = Duration.ofMinutes(30)
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val mapper = jacksonObjectMapper()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<CachedApp>>()
    private val indexFile = File(root, "index.json")
    private val blobs = File(root, "blobs")
    val tmpDir = File(root, "tmp")

    init {
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()
        blobs.mkdirs()
    }

    fun bySource(sourceKey: String): CachedApp? = readIndex()[sourceKey]?.let(::bySha256)

    fun bySha256(sha256: String): CachedApp? {
        val dir = File(blobs, sha256)
        val meta = File(dir, META)
        if (!meta.isFile) return null
        val stored: Stored = mapper.readValue(meta)
        dir.setLastModified(clock.millis())
        return CachedApp(sha256, stored.size, File(File(dir, EXTRACTED), stored.metadata.appPath), stored.metadata)
    }

    /** Runs [load] once per [key] across concurrent callers; the others wait for its result. */
    fun singleFlight(key: String, load: () -> CachedApp): CachedApp {
        val mine = CompletableFuture<CachedApp>()
        val running = inFlight.putIfAbsent(key, mine)
        if (running != null) {
            try {
                return running.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
        try {
            return load().also(mine::complete)
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, mine)
        }
    }

    /** Moves a verified [archive] into the cache under [sha256], extracting it with [extract]. */
    fun put(sourceKey: String, sha256: String, archive: File, extract: (archive: File, into: File) -> AppMetadata): CachedApp {
        bySha256(sha256)?.let { return it.also { index(sourceKey, sha256) } }
        val staging = Files.createTempDirectory(tmpDir.toPath(), "blob-").toFile()
        try {
            val stagedArchive = File(staging, ARCHIVE)
            Files.move(archive.toPath(), stagedArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val metadata = extract(stagedArchive, File(staging, EXTRACTED))
            val size = staging.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            mapper.writeValue(File(staging, META), Stored(size, metadata))
            val dir = File(blobs, sha256)
            synchronized(this) {
                if (!dir.exists()) Files.move(staging.toPath(), dir.toPath())
            }
        } finally {
            staging.deleteRecursively()
        }
        index(sourceKey, sha256)
        evict()
        return requireNotNull(bySha256(sha256))
    }

    @Synchronized
    fun evict() {
        val entries = blobs.listFiles { f -> f.isDirectory }?.map { it to dirSize(it) }?.sortedBy { it.first.lastModified() } ?: return
        var total = entries.sumOf { it.second }
        val protectedSince = clock.millis() - minAge.toMillis()
        for ((dir, size) in entries) {
            if (total <= maxBytes) break
            if (dir.lastModified() >= protectedSince) continue
            logger.info("Evicting cached artifact ${dir.name} ($size bytes)")
            dir.deleteRecursively()
            total -= size
        }
        val alive = blobs.list()?.toSet() ?: emptySet()
        writeIndex(readIndex().filterValues { it in alive })
    }

    @Synchronized
    private fun index(sourceKey: String, sha256: String) = writeIndex(readIndex() + (sourceKey to sha256))

    @Synchronized
    private fun readIndex(): Map<String, String> = if (indexFile.isFile) mapper.readValue(indexFile) else emptyMap()

    private fun writeIndex(index: Map<String, String>) {
        val tmp = File(tmpDir, "index.json.tmp")
        mapper.writeValue(tmp, index)
        Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun dirSize(dir: File): Long = File(dir, META).takeIf { it.isFile }
        ?.let { runCatching { mapper.readValue<Stored>(it).size }.getOrNull() }
        ?: dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private data class Stored(val size: Long, val metadata: AppMetadata)

    private companion object {
        const val ARCHIVE = "archive.zip"
        const val EXTRACTED = "x"
        const val META = "app.json"
    }
}
