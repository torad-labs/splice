// NEW: gpt-speed (docs/specs/gpt-speed.md, decision 2) — the UserPromptSubmit hook that catches /fast and /ultrafast
// before the model. The daemon holds each session's speed, so the script hands it the hook JSON (POST
// /hooks/speed/<head>) and prints what it answers: a decision that stops the prompt with the reply the person reads,
// or `{}` for a prompt that is not a speed command. Nothing reaches the model and no turn is spent.
//
// CHEAP ON EVERY OTHER PROMPT: the script calls the daemon only when the prompt opens with /fast, /ultrafast or the
// skill's sentinel; every other prompt costs a bash glob. The daemon decides what is a command (`/fastidious` is not).
//
// An unanswered toggle may have landed. Only retry a refused connection, never an ambiguous write.
//
// NO SECRET IN THE SCRIPT, NONE IN ARGV: the control port, the head key and the PATH of the daemon's 0600 turn-key
// header file, which curl reads with `-H @file` (the resume hook's reason, ResumeHook).
package splice.client.speed

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.login.HookScriptFiles
import splice.client.login.HookScriptFiles.shellSingleQuote
import splice.client.login.LoginInterception
import splice.client.resume.DaemonHook
import splice.client.resume.ResumeHook
import splice.core.client.DOOR_HOOK_KEY
import splice.core.util.JsonWire
import java.nio.file.Path

internal object SpeedHook : DaemonHook {
    const val SPEED_HOOK_SH: String = "splice-speed-hook.sh"

    override val name: String = "speed"
    override val fileName: String = SPEED_HOOK_SH
    override val withoutIt: String = "/fast and /ultrafast reach the model as words on this launch"

    private val unreachable = JsonWire.string(
        buildJsonObject {
            put("decision", "block")
            put(
                "reason",
                "splice's daemon did not answer. The speed is unconfirmed. Use the command with on or off " +
                    "to set it explicitly when connected.",
            )
        },
    )

    override fun script(controlPort: Int, authHeaderFile: Path, headKey: String): String = buildString {
        val d = "$"
        appendLine("#!/usr/bin/env bash")
        appendLine("# NEW (splice, gpt-speed): /fast and /ultrafast set this session's speed in the daemon, before the")
        appendLine("# model sees them. Every other prompt passes untouched.")
        appendLine("input=\"$d(cat)\"")
        appendLine("case \"${d}input\" in")
        for (opening in listOf("/fast", "/ultrafast", "$SPEED_SENTINEL ")) {
            appendLine("  *'\"prompt\":\"$opening'*|*'\"prompt\": \"$opening'*) ;;")
        }
        appendLine("  *) exit 0 ;;")
        appendLine("esac")
        appendLine("ask_splice_speed() {")
        appendLine("  curl -sSf --connect-timeout 1 -m \"${d}1\" -X POST \\")
        appendLine("    -H ${shellSingleQuote("@$authHeaderFile")} \\")
        appendLine("    -H 'Content-Type: application/json' --data-binary @- \\")
        appendLine("    \"http://127.0.0.1:$controlPort/hooks/speed/$headKey\" 2>/dev/null")
        appendLine("}")
        // curl 7 is a connect failure. All other failures can follow a successful toggle.
        appendLine("for pause in 0 0.2 0.4 0.8 1.6; do")
        appendLine("  if [ \"${d}pause\" != 0 ]; then sleep \"${d}pause\"; fi")
        appendLine("  out=\"$d(printf '%s' \"${d}input\" | ask_splice_speed ${ResumeHook.CURL_TIMEOUT_S})\"")
        appendLine("  code=$d?")
        appendLine("  [ \"${d}code\" -eq 7 ] || break")
        appendLine("done")
        appendLine("if [ \"${d}code\" -eq 0 ] && [ -n \"${d}out\" ]; then printf '%s' \"${d}out\"; exit 0; fi")
        // The read has no top-level prompt, so even an old daemon cannot mistake it for a second toggle.
        appendLine("if [ \"${d}code\" -ne 7 ]; then")
        appendLine("  out=\"$d(printf '{\"speed_after_no_reply\":%s}' \"${d}input\" | ask_splice_speed 2)\"")
        appendLine("  if [ \"$d?\" -eq 0 ] && [[ ${d}out == *'\"decision\"'* ]]; then")
        appendLine("    printf '%s' \"${d}out\"; exit 0")
        appendLine("  fi")
        appendLine("fi")
        // The daemon did not answer: on a dedicated ChatGPT head stop both /fast and /ultrafast, while on the
        // multi-provider door fail open for /fast so Claude Code's native /fast is never blocked when offline.
        val offlineCommands = if (headKey == DOOR_HOOK_KEY) "ultrafast" else "(fast|ultrafast)"
        appendLine("re='\"prompt\": ?\"(/|$SPEED_SENTINEL )$offlineCommands( [A-Za-z]*)?\"'")
        appendLine("if [[ ${d}input =~ ${d}re ]]; then printf '%s' ${shellSingleQuote(unreachable)}; fi")
        appendLine("exit 0")
    }

    /** One UserPromptSubmit entry. */
    override fun events(script: Path): Map<String, List<JsonObject>> = mapOf(
        LoginInterception.USER_PROMPT_SUBMIT to listOf(
            HookScriptFiles.hookEntry(script, HookScriptFiles.HOOK_TIMEOUT_SECONDS),
        ),
    )
}
