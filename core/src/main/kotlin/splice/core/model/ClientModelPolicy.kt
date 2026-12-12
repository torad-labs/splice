package splice.core.model

/** What a [ModelCatalog] declares to the client about which models it may pick. */
public data class ClientModelPolicy(
    /** Declared Claude tier to model id, kept even when a listing omits the model. One id may fill
     *  several tiers. */
    val tierModels: Map<String, String> = emptyMap(),
    /** The head forwards the client's own Claude login, so the client picks its models (2026-09-30): any id
     *  is admitted and nothing about models is declared to the client. Window hints can only raise counts;
     *  discounting a stated window still requires a Claude session with a learned divisor. [ModelCatalog.models] holds
     *  only labels and rate cards, and may be empty. */
    val open: Boolean = false,
    /** The head's readable model names, or null when it has none: what a client that refuses another lab's name
     *  in a model id sends instead of a selector ([ReadableIds]). */
    val readable: ReadableIds? = null,
    /** Explicit dynamic defaults, including those not mapped while no live model is known. */
    val firstModel: FirstModelDefaults? = null,
    /** Checked publication owns membership; an empty catalog is closed, not an open client roster. */
    val publishedOnly: Boolean = false,
    /** Gateway-served provider whose models come from live API discovery rather than hardcoded TOML rows. */
    val dynamicRoster: Boolean = false,
)

/** The settings that resolve against the first live published model, not positional fallback. */
public data class FirstModelDefaults(val pin: Boolean, val tiers: Set<String>)
