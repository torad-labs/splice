// The fields of an OpenAI Chat Completions request that more than one module names: the chat dialect, which sends
// them to a provider, and the gateway's Chat Completions route, which reads them from a client.
package splice.core.wire

/** `stream_options.include_usage`: asks that a streamed answer end on a chunk that reports its token counts. */
public const val INCLUDE_USAGE: String = "include_usage"
