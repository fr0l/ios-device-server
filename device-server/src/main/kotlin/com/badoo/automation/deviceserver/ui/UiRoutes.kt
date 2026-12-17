package com.badoo.automation.deviceserver.ui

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
                val simulators = withContext(Dispatchers.IO) { ui.simulators() }
                thumbnails.watch(simulators.simulators.map { it.udid }, interval)
                call.respond(simulators)
            }
            get("{udid}/thumb.jpg") {
                val bytes = thumbnails.thumbnail(requireNotNull(call.parameters["udid"]))
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                call.respondBytes(bytes, ContentType.Image.JPEG)
            }
            get("{udid}/screenshot.jpg") {
                val udid = requireNotNull(call.parameters["udid"])
                call.respondBytes(withContext(Dispatchers.IO) { thumbnails.fullScreenshot(udid) }, ContentType.Image.JPEG)
            }
        }
    }
}
