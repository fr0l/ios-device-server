package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException

class LeaseExpiredException(message: String) : DeviceNotFoundException(message)

class PoolSpecMismatchException(message: String) : RuntimeException(message)

class PoolNotReadyException(message: String) : RuntimeException(message)

class PoolStateConflictException(message: String) : RuntimeException(message)

class UnsupportedResetException(message: String) : RuntimeException(message)

/** The pool's base simulator, device type or runtime is gone, so no clone can ever be raised. */
class BaseSimulatorMissingException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
