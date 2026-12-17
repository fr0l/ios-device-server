package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.data.ErrorDto
import com.badoo.automation.deviceserver.simctl.SimCtlException
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The dashboard page and its API. */
fun Route.uiRoutes(ui: UiController, thumbnails: ThumbnailCache) {
    route("ui") {
        get { call.respondRedirect("/ui/index.html") }
        staticResources("/", "ui")
        route("api/simulators") {
            get {
                val interval = call.request.queryParameters["interval"]?.toIntOrNull()
                    ?: ThumbnailCache.DEFAULT_INTERVAL_SECONDS.toInt()
                val simulators = try {
                    withContext(Dispatchers.IO) { ui.simulators() }
                } catch (e: SimCtlException) {
                    return@get call.respond(HttpStatusCode.ServiceUnavailable, ErrorDto(e.javaClass.name, e.message, emptyList()))
                }
                thumbnails.watch(simulators.simulators.filter { it.booted }.map { it.udid }, interval)
                call.respond(simulators)
            }
            get("{udid}/thumb.jpg") {
                val bytes = thumbnails.thumbnail(requireNotNull(call.parameters["udid"]))
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                call.respondBytes(bytes, ContentType.Image.JPEG)
            }
            get("{udid}/screenshot.jpg") {
                val udid = requireNotNull(call.parameters["udid"])
                val bytes = try {
                    withContext(Dispatchers.IO) { thumbnails.fullScreenshot(udid) }
                } catch (e: SimCtlException) {
                    // Shut down, recycled or still booting: nothing to show, not a server fault
                    return@get call.respond(HttpStatusCode.NotFound, ErrorDto(e.javaClass.name, e.message, emptyList()))
                }
                call.respondBytes(bytes, ContentType.Image.JPEG)
            }
        }
    }
}
