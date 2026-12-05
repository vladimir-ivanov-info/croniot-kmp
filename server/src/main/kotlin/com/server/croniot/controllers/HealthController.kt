package com.server.croniot.controllers

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.jooq.DSLContext
import javax.inject.Inject

//   GET /health   200 {"status":"ok"} when the process answers and the database does,
//                 503 {"status":"degraded"} when the database does not.
//
// Public and unauthenticated on purpose: it is what Docker's healthcheck and an external
// uptime monitor poll. It therefore says nothing besides ok/degraded (no versions, no
// counts, no error text) and is cheap: one `SELECT 1`, capped at 2 s.
class HealthController(private val databaseCheck: () -> Boolean) {

    @Inject
    constructor(dsl: DSLContext) : this({ dsl.selectOne().fetch(); true })

    suspend fun health(call: ApplicationCall) {
        // JDBC blocks and ignores cancellation, so the check runs in its own scope and only the
        // wait for it is capped: a stuck connection pool cannot hold this request past the cap.
        val check = probeScope.async { runCatching(databaseCheck).getOrDefault(false) }
        val databaseUp = withTimeoutOrNull(DATABASE_TIMEOUT_MS) { check.await() } ?: false
        if (databaseUp) {
            call.respondText("""{"status":"ok"}""", ContentType.Application.Json)
        } else {
            call.respondText(
                """{"status":"degraded"}""",
                ContentType.Application.Json,
                HttpStatusCode.ServiceUnavailable,
            )
        }
    }

    private companion object {
        const val DATABASE_TIMEOUT_MS = 2_000L
        val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
