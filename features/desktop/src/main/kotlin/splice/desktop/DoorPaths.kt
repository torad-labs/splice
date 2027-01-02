package splice.desktop

/** The control port serves the current door and its original Desktop address. */
public const val DOOR_PATH: String = "/door"
public const val DESKTOP_PATH: String = "/desktop"

/** The gateway's own address, which every route added since 1.0.0 was planned is born under: the model list and the
 *  Responses route a client that speaks OpenAI Responses uses. */
public const val GATEWAY_MOUNT: String = "/gateway"
