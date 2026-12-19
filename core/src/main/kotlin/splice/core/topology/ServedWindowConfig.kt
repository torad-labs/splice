package splice.core.topology

import kotlinx.serialization.Serializable

/** `served_window = { url, field }`: where a provider reports the window it serves, and the dotted path to it in the
 *  JSON answer (llama-server's /props: `default_generation_settings.n_ctx`). */
@Serializable
public data class ServedWindowConfig(
    val url: String = "",
    val field: String = "",
)
