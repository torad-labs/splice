package splice.core.topology

private const val MIN_TCP_PORT = 1
private const val MAX_TCP_PORT = 65535
public val validPortRange: IntRange = MIN_TCP_PORT..MAX_TCP_PORT

/** The operator-facing topology diagnostics: text over values the caller already holds, since a call site has the port,
 *  the key and the head list in hand but not always the topology. */
public object TopologyMessages {

    /** Names both heads and the port so the operator sees the collision, not a phantom bind error. */
    public fun portCollisionMessage(port: Int, keys: List<String>): String =
        "port $port is claimed by ${keys.joinToString(" and ")}; give each head its own port"

    /** Distinct-from-"unknown-head" message for the ambiguous case: [keys] heads all map to [command].
     *  Naming every head points the operator at the topology collision instead of a phantom head. */
    public fun ambiguousHeadMessage(command: String, keys: List<String>): String =
        "ambiguous head '$command': heads ${keys.joinToString(" and ")} share that command; fix the topology"
}
