package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.simctl.SimCtlException
import java.io.File
import java.time.Duration

/** Screenshots through `simctl io screenshot`: no in-simulator driver needed. */
class ScreenshotService(
    private val shell: IShellCommand,
    private val store: ArtifactStore
) {
    enum class Format(val simctlType: String, val extension: String, val contentType: String) {
        Png("png", "png", "image/png"),
        Jpeg("jpeg", "jpg", "image/jpeg")
    }

    class Screenshot(val file: File, val format: Format)

    fun capture(target: LeaseTarget, format: Format, scaled: Boolean): Screenshot {
        val file = store.newFile(target.ref, "screenshot", format.extension)
        run(listOf("/usr/bin/xcrun", "simctl", "io", target.udid, "screenshot", "--type=${format.simctlType}", file.absolutePath))
        if (scaled) {
            run(listOf("/usr/bin/sips", "-Z", "$SCALED_MAX_PIXELS", file.absolutePath))
        }
        return Screenshot(file, format)
    }

    private fun run(command: List<String>) {
        val result = shell.exec(command, timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("${command.first()} failed: ${result.stdErr.trim()}")
    }

    private companion object {
        const val SCALED_MAX_PIXELS = 1024
        val TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
