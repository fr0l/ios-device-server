package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.command.IShellCommand
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.time.Duration

/** Reads property lists (XML, binary or OpenStep text) as JSON through `plutil`. */
class PlistJson(private val shell: IShellCommand) {
    private val mapper = jacksonObjectMapper()

    fun read(file: File): JsonNode {
        val result = shell.exec(listOf("/usr/bin/plutil", "-convert", "json", "-o", "-", file.absolutePath), timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw IllegalStateException("plutil cannot read ${file.name}: ${result.stdErr.trim()}")
        return mapper.readTree(result.stdOut)
    }

    fun parse(text: String): JsonNode {
        val file = File.createTempFile("plist-", ".plist")
        try {
            file.writeText(text)
            return read(file)
        } finally {
            file.delete()
        }
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
