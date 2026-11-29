package splice.server

import io.ktor.http.HttpStatusCode

internal object ServerStateWrite {
    val retired = ServerAnswer.Refused(
        HttpStatusCode.ServiceUnavailable,
        "this server worker no longer owns mutable state",
    )
}
