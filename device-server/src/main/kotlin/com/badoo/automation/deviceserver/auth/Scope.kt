package com.badoo.automation.deviceserver.auth

/** Permission granted to a principal. `admin` implies every other scope. */
enum class Scope(val id: String) {
    LEASE("lease"),
    TESTS("tests"),
    ADMIN("admin");

    companion object {
        fun parse(id: String): Scope =
            entries.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown scope \"$id\", expected one of ${entries.map { it.id }}")
    }
}
