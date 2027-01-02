package splice.mods.grant

/** One capability the mod called [name] was not granted, the [uses] it is needed for, and how to grant it. */
internal class ModOffer(name: String, val capability: String, val uses: List<String>) {
    private val one = uses.size == 1

    val command: String = "splice mod enable $name --grant $capability"

    /** What is withheld. The rest of the mod runs. */
    val text: String = "$name uses ${listed()}, which ${if (one) "needs" else "need"} the capability $capability. " +
        "You have not granted it, so Splice withholds ${if (one) "it" else "them"} and runs the rest."

    fun line(): String = "$text To grant it: $command"

    private fun listed(): String =
        if (one) uses.single() else uses.dropLast(1).joinToString(", ") + " and " + uses.last()
}
