package com.badoo.automation.deviceserver.host.management

import java.io.InputStream
import java.io.OutputStream

/** Copies [input] to [output] and returns the byte count; throws [onExceeded] once more than [limit] bytes arrive. */
internal fun copyAtMost(input: InputStream, output: OutputStream, limit: Long, onExceeded: () -> Exception): Long {
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) return copied
        copied += read
        if (copied > limit) throw onExceeded()
        output.write(buffer, 0, read)
    }
}
