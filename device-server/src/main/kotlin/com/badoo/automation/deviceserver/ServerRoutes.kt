package com.badoo.automation.deviceserver

import com.badoo.automation.deviceserver.auth.AuthenticationException
import com.badoo.automation.deviceserver.auth.ForbiddenException
import com.badoo.automation.deviceserver.auth.QuotaExceededException
import com.badoo.automation.deviceserver.auth.Scope
import com.badoo.automation.deviceserver.auth.requireScope
import com.badoo.automation.deviceserver.controllers.DevicesController
import com.badoo.automation.deviceserver.controllers.PoolController
import com.badoo.automation.deviceserver.data.ErrorDto
import com.badoo.automation.deviceserver.data.toDto
import com.badoo.automation.deviceserver.errors.AgentException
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
                is AuthenticationException -> HttpStatusCode.Unauthorized
                is ForbiddenException -> HttpStatusCode.Forbidden
                is QuotaExceededException -> HttpStatusCode.TooManyRequests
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

            // Auth failures are in the audit log; quota, capacity and agent client errors are expected load
            val expected = cause is OverCapacityException || cause is PoolNotReadyException ||
                cause is FileNotFoundException || cause is AuthenticationException || cause is ForbiddenException ||
                cause is QuotaExceededException || (cause is AgentException && cause.errorCode.httpStatus < 500)
            if (!expected) {
                logger.error(marker, "HTTP_API: $path | Error: ${cause.message}", cause)
            }

            if (cause is AuthenticationException) {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"device-server\"")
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
            call.requireScope(Scope.ADMIN)
            val spec = receivePoolSpec(call) ?: throw PoolSpecMismatchException("Invalid pool spec: empty body")
            call.respond(poolController.enable(spec))
        }
        delete {
            call.requireScope(Scope.ADMIN)
            call.respond(poolController.disable())
        }
        get {
            call.respond(poolController.status())
        }
        // Empty body keeps the current spec
        post("recycle") {
            call.requireScope(Scope.ADMIN)
            call.respond(poolController.recycle(receivePoolSpec(call)))
        }
        post("clones/{udid}/recycle") {
            call.requireScope(Scope.ADMIN)
            call.respond(poolController.recycleClone(requireNotNull(call.parameters["udid"])))
        }
    }
}

private suspend fun receivePoolSpec(call: ApplicationCall): PoolSpec? {
    val body = call.request.receiveChannel().toInputStream().readBytes()
    if (body.all { it.toInt().toChar().isWhitespace() }) return null
    return try {
        JsonMapper().fromJson<PoolSpec>(body.inputStream())
    } catch (e: JsonProcessingException) {
        throw PoolSpecMismatchException("Invalid pool spec: ${e.originalMessage}")
    }
}
