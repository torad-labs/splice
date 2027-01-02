package splice.core.server

/** How a joined gateway answers this machine now: the [name] and [url] splice.toml gives it, and [person], whose key
 *  this machine holds there, or [refusal], why it can't be used, naming the gateway's address. */
public data class JoinedGatewayReading(
    val name: String,
    val url: String,
    val person: String?,
    val refusal: String?,
) {
    /** One line about it, as `splice join` and `splice status` print it. */
    public fun said(): String = "gateway $name  " + (refusal ?: "$url accepts this machine's key, issued to $person")
}
