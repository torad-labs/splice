package splice.server.state

import io.ktor.http.HttpStatusCode
import splice.server.routes.ServerAnswer
internal object ServerStateWrite {
    val retired = ServerAnswer.Refused(
        HttpStatusCode.ServiceUnavailable,
        "this server worker no longer owns mutable state",
    )
}
