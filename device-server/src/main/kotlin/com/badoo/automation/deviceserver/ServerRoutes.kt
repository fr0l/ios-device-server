package com.badoo.automation.deviceserver

import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.controllers.DevicesController
import com.badoo.automation.deviceserver.controllers.PoolController
import com.badoo.automation.deviceserver.data.ErrorDto
import com.badoo.automation.deviceserver.data.toDto
import com.badoo.automation.deviceserver.host.management.errors.DeviceCreationException
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.management.errors.NoAliveNodesException
import com.badoo.automation.deviceserver.host.management.errors.OverCapacityException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.PoolNotReadyException
import com.badoo.automation.deviceserver.host.pool.PoolSpec
import com.badoo.automation.deviceserver.host.pool.PoolSpecMismatchException
import com.badoo.automation.deviceserver.host.pool.PoolStateConflictException
import com.badoo.automation.deviceserver.host.pool.UnsupportedResetException
import com.fasterxml.jackson.core.JsonProcessingException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.jvm.javaio.*
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException

private val logger = LoggerFactory.getLogger(DevicesController::class.java.simpleName)

internal fun Application.installStatusPages() {
    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call: ApplicationCall, status: HttpStatusCode ->
            val error = ErrorDto("RouteNotFound", call.request.uri, emptyList())
            call.respond(status, hashMapOf("error" to error))
        }

        exception<Throwable> { call: ApplicationCall, cause: Throwable ->
            val statusCode = when (cause) {
                is AgentException -> HttpStatusCode.fromValue(cause.errorCode.httpStatus)
                is LeaseExpiredException -> HttpStatusCode.Gone
                is PoolSpecMismatchException, is UnsupportedResetException -> HttpStatusCode.BadRequest
                is PoolStateConflictException -> HttpStatusCode.Conflict
                is PoolNotReadyException -> HttpStatusCode.ServiceUnavailable
                is IllegalArgumentException -> HttpStatusCode(422, "Unprocessable Entity")
                is IllegalStateException -> HttpStatusCode.Conflict
                is DeviceNotFoundException -> HttpStatusCode.NotFound
                is FileNotFoundException -> HttpStatusCode.NotFound
                is NoAliveNodesException -> HttpStatusCode.TooManyRequests
                is OverCapacityException -> HttpStatusCode.TooManyRequests
                is DeviceCreationException -> HttpStatusCode.ServiceUnavailable
                else -> HttpStatusCode.InternalServerError
            }
            val path = call.request.path()
            val marker = MapEntriesAppendingMarker(
                mapOf(
                    "http_api" to path, "exception_class" to cause.javaClass.canonicalName
                )
            )

            val isClientError = cause is AgentException && cause.errorCode.httpStatus < 500
            if (cause !is OverCapacityException && cause !is PoolNotReadyException && cause !is FileNotFoundException && !isClientError) {
                logger.error(marker, "HTTP_API: $path | Error: ${cause.message}", cause)
            }

            if (cause is PoolNotReadyException) {
                call.response.header(HttpHeaders.RetryAfter, "10")
            }

            call.respond(
                statusCode, hashMapOf(
                    "error" to cause.toDto()
                )
            )
        }
    }
}

internal fun Route.poolRoutes(poolController: PoolController) {
    route("pool") {
        post {
            val spec = try {
                JsonMapper().fromJson<PoolSpec>(call.request.receiveChannel().toInputStream())
            } catch (e: JsonProcessingException) {
                throw PoolSpecMismatchException("Invalid pool spec: ${e.originalMessage}")
            }
            call.respond(poolController.enable(spec))
        }
        delete {
            call.respond(poolController.disable())
        }
        get {
            call.respond(poolController.status())
        }
    }
}
