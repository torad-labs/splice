package splice.server.audit

/** Where an audited action was authorized, independently of the owner's spelling. */
internal sealed class AuditActor(val id: String, val kind: String) {
    class Control(id: String = CONTROL_ACTOR) : AuditActor(id, "control")

    class User(id: String) : AuditActor(id, "user")

    class Service(id: String) : AuditActor(id, "service")
}
