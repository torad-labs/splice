[README](../../README.md) · [Wiki Home](README.md)

# Other Coding Harnesses on the Gateway

Claude Code is not the only program that can run on Splice. A coding harness that speaks an OpenAI API can ask the gateway for its turns and run on the plans and keys Splice already holds. This page lists the harnesses Splice knows, what each needs in its own config, and what is known not to work.

A coding harness here means a program you type into, such as OpenCode, Pi or Codex CLI. It is not the tool loop Splice runs for a gateway tool, and it is not the [harness catalog for peers and MCP sync](peers-and-harnesses.md).

[The harnesses](#the-harnesses) · [`splice harness`](#splice-harness) · [What every harness needs](#what-every-harness-needs) · [OpenCode](#opencode) · [Pi](#pi) · [Codex CLI](#codex-cli)

## The harnesses

| Harness | Command | Speaks | Its config file | Read at version |
|---|---|---|---|---|
| OpenCode | `opencode` | OpenAI Chat Completions | `~/.config/opencode/opencode.json`, or `opencode/opencode.json` under `XDG_CONFIG_HOME` | 1.19.6 |
| Pi | `pi` | OpenAI Chat Completions | `~/.pi/agent/models.json`, or `models.json` under `PI_CODING_AGENT_DIR` | 1.12.0 |
| Codex CLI | `codex` | OpenAI Responses | `~/.codex/config.toml`, or `config.toml` under `CODEX_HOME` | 0.180.0 |

"Read at version" is the version whose own requests these facts were read from. A newer version may differ.

## `splice harness`

```bash
splice harness
```

Lists every harness Splice knows, whether its command is on your `PATH`, the API it speaks, and the config file it reads on this machine:

```text
Coding harnesses that run on the Splice gateway at http://127.0.0.1:3096/gateway/v1

  opencode  OpenCode   installed      OpenAI Chat Completions  /home/you/.config/opencode/opencode.json
  pi        Pi         not installed  OpenAI Chat Completions  /home/you/.pi/agent/models.json
  codex     Codex CLI  installed      OpenAI Responses         /home/you/.codex/config.toml

`splice harness <name>` says how one is pointed at the gateway and what is known not to work.
```

```bash
splice harness codex
```

Says where that harness's command was found, the gateway address that answers it, its config file and whether it exists yet, how that config names a gateway, and what is known not to work.

```bash
splice harness --json
```

Prints the same facts as one line of JSON: `gateway`, and a `harnesses` array whose entries carry `id`, `title`, `installed` (the path, left out when the command is not on `PATH`), `api`, `endpoint`, `config`, `config_exists`, `config_variable`, `tested`, `pointed` and `limits`.

The command only reads. It does not need the daemon, it runs no harness, and it changes no file. A name it does not know, or a line it cannot read, exits 2 and says what to type.

## What every harness needs

- **The address:** `http://127.0.0.1:<control port>/gateway/v1`. `splice harness` prints it with your port.
- **The key:** the terminal's key, which Splice keeps in `~/.splice/state/terminal-key`. Point the harness at the file instead of copying the key into its config, so a rotated key keeps working.
- **A model:** any id `splice claude` lists, such as `claude-<provider>--<model>`.

A turn from a harness counts against the provider's plan and shows on Activity like any other.

## OpenCode

OpenCode speaks Chat Completions, which the gateway answers for every model it serves. In `opencode.json`, a provider that uses `@ai-sdk/openai-compatible` names the gateway:

```json
{
  "provider": {
    "splice": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "Splice",
      "options": {
        "baseURL": "http://127.0.0.1:3096/gateway/v1",
        "apiKey": "{file:/home/you/.splice/state/terminal-key}"
      },
      "models": {
        "claude-anthropic--claude-opus-5-5": { "name": "Claude Opus 5.5", "limit": { "context": 200000, "output": 32000 } }
      }
    }
  }
}
```

Then pick the model in OpenCode, or start on it:

```bash
opencode --model splice/claude-anthropic--claude-opus-5-5
```

Known not to work:

- OpenCode never asks a gateway for its models. It offers the models its config lists, each with the context window written there, so a model the gateway gains later is not offered until the config names it.
- It asks for a title for each new conversation in a request of its own, which is a turn like any other.

## Pi

Pi speaks Chat Completions too. In `models.json`, a provider with `api` set to `openai-completions` names the gateway, and `apiKey` can be a command that prints the key:

```json
{
  "providers": {
    "splice": {
      "name": "Splice",
      "baseUrl": "http://127.0.0.1:3096/gateway/v1",
      "api": "openai-completions",
      "apiKey": "!cat /home/you/.splice/state/terminal-key",
      "models": [
        { "id": "claude-anthropic--claude-opus-5-5", "name": "Claude Opus 5.5", "reasoning": true, "contextWindow": 200000, "maxTokens": 32000 }
      ]
    }
  }
}
```

```bash
pi --provider splice --model claude-anthropic--claude-opus-5-5
```

Known not to work:

- Pi never asks a gateway for its models. It offers the models its config lists, each with the context window written there, so a model the gateway gains later is not offered until the config names it.

## Codex CLI

Codex CLI speaks OpenAI Responses. The gateway answers Responses for a ChatGPT sign-in and for a provider set up with `dialect = "openai-responses"`; a model of any other provider is refused by name. See [Codex and other OpenAI Responses clients](door-and-launchers.md#codex-and-other-openai-responses-clients).

Codex reads a `[model_providers.<id>]` table with `base_url` the gateway's address and `wire_api = "responses"`, and the command under `[model_providers.<id>.auth]` prints the key. Its `config.toml` is shared with the ChatGPT desktop app, so `model_provider` at the top of that file moves the app as well as the command line. Name the gateway per run or in a profile instead.

Splice does not write any harness's config yet.

## Related pages

- [Door and launchers](door-and-launchers.md): the gateway's routes for OpenAI clients, the model list and the keys.
- [CLI reference](cli-reference.md#coding-harnesses-splice-harness): `splice harness`.
- [Peers and harnesses](peers-and-harnesses.md): messaging between sessions, and the harnesses Splice syncs MCP servers to.
