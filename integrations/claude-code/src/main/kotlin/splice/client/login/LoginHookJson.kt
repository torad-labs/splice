// NEW: v0.4.0 V4-13 — the bash that reads the TOP-LEVEL "prompt" string out of the hook's JSON
// input, decoding it. The hook used to pattern-match the raw JSON, which is not the prompt: field
// order, nesting and escapes (a JSON-escaped tab, or a backslash-solidus spelling of /login) all
// changed what it saw. This scanner walks the bytes once, tracks depth, decodes string escapes
// (\n \t \r \b \f, the quoted pair, and a \uXXXX that spells an ASCII character; any other \uXXXX is
// kept literal, since no command holds one) and returns the value of the depth-1 "prompt" key,
// whatever comes before or after it. No jq, no interpreter: the hook's own no-dependency rule.
// Byte-wise under LC_ALL=C so a long paste costs one pass; the caller skips the scan
// unless the raw input mentions what it looks for ([LoginHookJson.promptAmong]).
package splice.client.login

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The bash text with `%D%` standing for `$`, so the Kotlin raw string carries no templates. */
private val SCANNER = """
    |json_prompt() {
    |  local LC_ALL=C
    |  local s=%D%input n c depth=0 instr='' esc='' key='' cur='' expect=key i=0
    |  n=%D%{#s}
    |  while (( i < n )); do
    |    c=%D%{s:i:1}
    |    if [ -n "%D%instr" ]; then
    |      if [ -n "%D%esc" ]; then
    |        case %D%c in
    |          n) cur+=%D%'\n' ;;
    |          t) cur+=%D%'\t' ;;
    |          r) cur+=%D%'\r' ;;
    |          b) cur+=%D%'\b' ;;
    |          f) cur+=%D%'\f' ;;
    |          u) c=%D%{s:i+1:4}; i=%D%((i + 4))
    |             if [[ %D%c == 00[0-7]* ]]; then printf -v c '%b' "\\x%D%{c:2}"; else c="\\u%D%c"; fi
    |             cur+=%D%c ;;
    |          *) cur+=%D%c ;;
    |        esac
    |        esc=''
    |      elif [ "%D%c" = '\' ]; then esc=1
    |      elif [ "%D%c" = '"' ]; then
    |        instr=''
    |        if [ "%D%depth" = 1 ]; then
    |          if [ "%D%expect" = key ]; then key=%D%cur
    |          elif [ "%D%key" = prompt ]; then prompt=%D%cur; return 0
    |          fi
    |        fi
    |      else cur+=%D%c
    |      fi
    |    else
    |      case %D%c in
    |        '"') instr=1 cur='' ;;
    |        '{' | '[') depth=%D%((depth + 1)) ;;
    |        '}' | ']') depth=%D%((depth - 1)) ;;
    |        ':') [ "%D%depth" = 1 ] && expect=value ;;
    |        ',') [ "%D%depth" = 1 ] && expect=key ;;
    |      esac
    |    fi
    |    i=%D%((i + 1))
    |  done
    |  return 1
    |}
""".trimMargin() + "\n"

// why: a command line is a few hundred bytes; a prompt past this is an ordinary one, never scanned
private const val MAX_SCAN_BYTES = 16384

internal object LoginHookJson {
    /** Defines `json_prompt`: reads `$input`, sets `$prompt` and returns 0 when a top-level prompt
     *  string exists, 1 otherwise. */
    fun scanner(): String = SCANNER.replace("%D%", "$")

    /** The bash condition that the raw input holds [pattern], a glob whose fixed text is quoted. */
    fun holds(pattern: String): String = "${'$'}input == *$pattern*"

    /** [scanner] for an input that meets [asked], a bash condition on its raw text, or spells a character by its
     *  \uXXXX, which could hide what [asked] looks for. Any other input, and a large paste, is an ordinary prompt and
     *  is never scanned: a command line is a few hundred bytes, which keeps the hook well inside its budget. [ordinary] is
     *  what bash runs for those. */
    fun promptAmong(asked: String, ordinary: String): String = buildString {
        val d = "$"
        appendLine("[[ $asked || ${holds("'\\u00'[2-7]")} ]] || $ordinary")
        appendLine("[ \"$d{#input}\" -le $MAX_SCAN_BYTES ] || $ordinary")
        append(scanner())
    }

    /** The hook's decision as real JSON: the turn blocked, and [reason] shown to the person. */
    fun block(reason: String): String = Json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("decision", "block")
            put("reason", reason)
        },
    )
}
