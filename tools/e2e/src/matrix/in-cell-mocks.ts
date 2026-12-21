#!/usr/bin/env bun
// In-cell loopback fixture server: runs INSIDE a private network namespace (`bwrap --unshare-net`)
// or local sandbox so `127.0.0.1` has both:
//   1. An offline Cloudflare R2 release server (`/latest/`, `/v<candidate>/`, `/v<prev>/`, and
//      `/v99.9.9/` invalid archive for pre-activation rejection).
//   2. A multi-dialect streaming vendor mock (`openai-chat`, `openai-responses`, `anthropic-passthrough`,
//      OAuth token + quota endpoints, and file-gated slow SSE streaming `SCENARIO:stream-hold:<tag>`
//      so daemon handover / restart / upgrade executes deterministically mid-stream).

import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { recordHandledError } from "../../../gate/src/lib/handled-error.ts";
import { artifactHashes, fileDigest, type ArtifactHashes } from "./journey-results.ts";

export interface InCellMockManifest {
  readonly jarPath: string;
  readonly shimFile: string;
  readonly installerPath: string;
  readonly gatewayVersion: string;
  readonly previousVersion: string;
  /** Optional real previous-fingerprint jar (from recutJar) for real rollback daemon boot. */
  readonly previousJarPath?: string;
  readonly previousShimFile?: string;
  /** An additional release under its own version, without moving /latest. */
  readonly candidateVersion?: string;
  readonly candidateJarPath?: string;
  readonly candidateShimFile?: string;
  readonly seatdAssets: Record<string, { readonly path: string; readonly sha256: string }>;
  readonly holdDir: string;
  readonly holdTimeoutMs?: number;
  readonly readyFile: string;
  readonly requestsFile: string;
}

export interface InCellMockReady {
  readonly port: number;
  readonly origin: string;
  readonly latestUrl: string;
  readonly versionUrl: string;
  readonly previousUrl: string;
  readonly brokenVersion: string;
  readonly brokenUrl: string;
  readonly candidateUrl?: string;
  readonly chatBaseUrl: string;
  readonly responsesBaseUrl: string;
  readonly anthropicBaseUrl: string;
}

/** Pin the release independently of the guest's mount point. */
export function stageReleaseDigests(jarPath: string, shimFile: string, installerPath: string): string {
  const path = jarPath + ".matrix-digests.json";
  const digests = artifactHashes({ jar: jarPath, launcher: shimFile, installer: installerPath });
  writeFileSync(path, JSON.stringify(digests) + "\n", { mode: 0o444 });
  return path;
}

function releaseDigests(jarPath?: string): Partial<ArtifactHashes> {
  if (!jarPath) return {};
  const path = jarPath + ".matrix-digests.json";
  return existsSync(path) ? JSON.parse(readFileSync(path, "utf8")) : {};
}

function fileAsset(path: string, digest?: string) {
  return { body: Bun.file(path), sha256: () => digest ??= fileDigest(path) };
}

function synthetic(body: string) {
  return { body, sha256: () => createHash("sha256").update(body).digest("hex") };
}

type Asset = ReturnType<typeof fileAsset> | ReturnType<typeof synthetic>;

function releaseRoutes(m: InCellMockManifest) {
  const brokenVersion = "99.9.9";
  const current = releaseDigests(m.jarPath);
  const previous = releaseDigests(m.previousJarPath);
  const installer = fileAsset(m.installerPath, current.installer);
  const seatd = Object.entries(m.seatdAssets).map(([name, file]) => file.sha256 + "  " + name);

  function release(jar: Asset, shim: Asset) {
    let sums: string | undefined;
    return (name: string) => {
      if (name === "sha256sums.txt") {
        sums ??= [
          jar.sha256() + "  splice.jar",
          shim.sha256() + "  splice-launch",
          installer.sha256() + "  install.sh",
          ...seatd,
        ].join("\n") + "\n";
        return new Response(sums);
      }
      if (name === "splice.jar") return new Response(jar.body);
      if (name === "splice-launch") return new Response(shim.body);
      if (name === "install.sh") return new Response(installer.body);
      const file = m.seatdAssets[name];
      if (file && existsSync(file.path)) return new Response(Bun.file(file.path));
      return new Response("not found", { status: 404 });
    };
  }

  const latest = release(fileAsset(m.jarPath, current.jar), fileAsset(m.shimFile, current.launcher));
  const routes = new Map([["latest", latest], ["v" + m.gatewayVersion, latest]]);
  routes.set("v" + m.previousVersion, release(
    m.previousJarPath ? fileAsset(m.previousJarPath, previous.jar) : synthetic("synthetic previous jar\n"),
    m.previousShimFile ? fileAsset(m.previousShimFile, previous.launcher)
      : synthetic('#!/bin/sh\nSPLICE_GATEWAY_VERSION="' + m.previousVersion + '"\nSPLICE_SHIM_VERSION="shim-26"\n'),
  ));
  // Valid checksum, invalid archive. This must never qualify as a failed service activation.
  routes.set("v" + brokenVersion, release(
    synthetic("NOT_A_VALID_ZIP_POISON_CANDIDATE_JAR\n"),
    synthetic(readFileSync(m.shimFile, "utf8").replace(/SPLICE_GATEWAY_VERSION="[^"]+"/,
      'SPLICE_GATEWAY_VERSION="' + brokenVersion + '"')),
  ));
  if (m.candidateVersion !== undefined || m.candidateJarPath || m.candidateShimFile) {
    if (!m.candidateVersion || !m.candidateJarPath || !m.candidateShimFile ||
        !/^[0-9][\w.+-]*$/.test(m.candidateVersion) || routes.has("v" + m.candidateVersion)) {
      throw new Error("matrix candidate needs a distinct unprefixed version, jar and shim");
    }
    const candidate = releaseDigests(m.candidateJarPath);
    routes.set("v" + m.candidateVersion, release(
      fileAsset(m.candidateJarPath, candidate.jar),
      fileAsset(m.candidateShimFile, candidate.launcher),
    ));
  }
  return { routes, brokenVersion };
}

// Read only user message content. Metadata, the assistant's reply, and the session
// header are never sources of history. An old hold tag cannot pause a new turn.
function scenario(body: Record<string, unknown>, prefix: string) {
  const input = body.messages ?? body.input;
  const prompts: string[] = [];
  if (typeof input === "string") prompts.push(input);
  if (Array.isArray(input)) {
    for (const row of input) {
      if (row?.role !== "user") continue;
      const content = row.content;
      const parts = Array.isArray(content) ? content : [content];
      prompts.push(parts.map((part) => {
        if (typeof part === "string") return part;
        return part?.type === "text" || part?.type === "input_text" ? part.text : "";
      }).join("\n"));
    }
  }
  const prompt = prompts.pop()?.trim() ?? "";
  // Chat placements can append a capability paragraph or an extra part to the first prompt.
  const remember = /^SCENARIO:remember:([A-Za-z0-9_.-]+)(?:\r?\n|$)/;
  if (remember.test(prompt)) return { prefix: "", text: "Remembered. END" };
  if (/^SCENARIO:recall(?:\r?\n|$)/.test(prompt)) {
    const nonce = prompts.reverse().map((p) => remember.exec(p.trim())?.[1]).find(Boolean);
    return { prefix: "", text: nonce ? "Recall:" + nonce + ". END" : "No history. END" };
  }
  const tag = /SCENARIO:stream-hold:([A-Za-z0-9_.-]+)/.exec(prompt)?.[1];
  return {
    prefix,
    tag,
    text: tag ? "Stream survived handover (" + tag + "). END" : "Hello from the matrix mock. END",
  };
}

async function released(tag: string | undefined, m: InCellMockManifest): Promise<boolean> {
  if (!tag) return true;
  mkdirSync(m.holdDir, { recursive: true });
  const releaseFile = join(m.holdDir, tag + ".release");
  writeFileSync(join(m.holdDir, tag + ".started"), Date.now() + "\n");
  const deadline = Date.now() + (m.holdTimeoutMs ?? 15_000);
  while (Date.now() < deadline) {
    if (existsSync(releaseFile)) return true;
    await Bun.sleep(40);
  }
  return false;
}

const expired = { type: "error", error: { type: "api_error", message: "mock stream hold expired" } };
type Send = (payload: Record<string, unknown> | "[DONE]") => void;

function streamReply(
  manifest: InCellMockManifest,
  tag: string | undefined,
  start: (send: Send) => void,
  finish: (send: Send) => void | Promise<void>,
) {
  const encoder = new TextEncoder();
  let send: Send;
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      send = (payload) => {
        const name = payload !== "[DONE]" && payload.type ? "event: " + payload.type + "\n" : "";
        const data = payload === "[DONE]" ? payload : JSON.stringify(payload);
        controller.enqueue(encoder.encode(name + "data: " + data + "\n\n"));
      };
      start(send);
    },
    async pull(controller) {
      if (await released(tag, manifest)) await finish(send);
      else send(expired);
      controller.close();
    },
  });
  return new Response(stream, {
    headers: { "content-type": "text/event-stream; charset=utf-8", "cache-control": "no-cache" },
  });
}

export async function startInCellMocks(manifest: InCellMockManifest): Promise<{
  readonly ready: InCellMockReady;
  stop(): void;
}> {
  const { routes, brokenVersion } = releaseRoutes(manifest);
  const logRequest = (method: string, path: string) => {
    try {
      mkdirSync(dirname(manifest.requestsFile), { recursive: true });
      writeFileSync(manifest.requestsFile, `${method} ${path}\n`, { flag: "a" });
    } catch (err) {
      recordHandledError("e2e.in-cell-mocks.request-log", err);
    }
  };

  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    idleTimeout: 60,
    async fetch(req) {
      const url = new URL(req.url);
      const path = url.pathname;
      logRequest(req.method, path);

      // ── 1. R2 Release CDN ──────────────────────────────────────────────────────────────────────
      if (path === "/install.sh") return new Response(Bun.file(manifest.installerPath));
      const [, version, name, extra] = path.split("/");
      const release = version && routes.get(version);
      if (release && name && extra === undefined) return release(name);

      // ── 2. OpenAI Chat Dialect (`/chat/...`) ───────────────────────────────────────────────────
      if ((path.startsWith("/chat/") && path.endsWith("/models")) || path === "/v1/models") {
        return Response.json({
          object: "list",
          data: [{ id: "mock-chat", object: "model", context_window: 128000 }],
        });
      }
      if (path.startsWith("/chat/") && path.endsWith("/chat/completions")) {
        const body = await req.json() as Record<string, unknown>;
        const { prefix, tag, text } = scenario(body, "Chunk-1 ");
        const model = String(body.model ?? "mock-chat");
        if (body.stream !== true) {
          if (!await released(tag, manifest)) return Response.json(expired, { status: 504 });
          return Response.json({
            id: "chatcmpl-matrix-1",
            object: "chat.completion",
            model,
            choices: [{ index: 0, message: { role: "assistant", content: text }, finish_reason: "stop" }],
            usage: { prompt_tokens: 24, completion_tokens: 8, total_tokens: 32 },
          });
        }
        const chunk = { id: "chatcmpl-matrix-s1", object: "chat.completion.chunk", model };
        return streamReply(manifest, tag, (send) => {
          send({
            ...chunk,
            choices: [{ index: 0, delta: { role: "assistant", content: prefix }, finish_reason: null }],
          });
        }, async (send) => {
          for (const content of text.match(/\S+\s*/g) ?? []) {
            await Bun.sleep(15);
            send({ ...chunk, choices: [{ index: 0, delta: { content }, finish_reason: null }] });
          }
          send({
            ...chunk,
            choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
            usage: { prompt_tokens: 24, completion_tokens: 12, total_tokens: 36 },
          });
          send("[DONE]");
        });
      }

      // ── 3. OpenAI Responses / Codex Dialect (`/responses/...`) ─────────────────────────────────
      if (path.endsWith("/wham/usage")) {
        return Response.json({
          plan_type: "pro",
          rate_limit: {
            primary_window: { used_percent: 14, limit_window_seconds: 18000, reset_after_seconds: 3600 },
            secondary_window: { used_percent: 42, limit_window_seconds: 604800, reset_after_seconds: 86400 },
          },
        });
      }
      if (path.startsWith("/responses/") && path.endsWith("/responses")) {
        const body = await req.json() as Record<string, unknown>;
        const { prefix, tag, text } = scenario(body, "Codex-1 ");
        return streamReply(manifest, tag, (send) => {
          send({ type: "response.created", response: { id: "resp_matrix_1", status: "in_progress" } });
          if (prefix) send({ type: "response.output_text.delta", delta: prefix });
        }, (send) => {
          send({ type: "response.output_text.delta", delta: text });
          send({
            type: "response.completed",
            response: {
              id: "resp_matrix_1",
              status: "completed",
              output: [
                {
                  type: "message",
                  role: "assistant",
                  content: [{ type: "output_text", text: prefix + text }],
                },
              ],
              usage: { input_tokens: 30, output_tokens: 10, total_tokens: 40 },
            },
          });
        });
      }

      // ── 4. Anthropic Passthrough Dialect (`/anthropic/...`) ────────────────────────────────────
      if (path.startsWith("/anthropic/") && path.endsWith("/messages/count_tokens")) {
        return Response.json({ input_tokens: 18 });
      }
      if (path.startsWith("/anthropic/") && path.endsWith("/messages")) {
        const body = await req.json() as Record<string, unknown>;
        const { prefix, tag, text } = scenario(body, "Passthrough-1 ");
        if (body.stream !== true) {
          if (!await released(tag, manifest)) return Response.json(expired, { status: 504 });
          return Response.json({
            id: "msg_matrix_1",
            type: "message",
            role: "assistant",
            model: String(body.model ?? "claude-sonnet-4-6"),
            content: [{ type: "text", text }],
            stop_reason: "end_turn",
            stop_sequence: null,
            usage: { input_tokens: 20, output_tokens: 9 },
          });
        }
        const delta = (text: string) => ({
          type: "content_block_delta", index: 0, delta: { type: "text_delta", text },
        });
        return streamReply(manifest, tag, (send) => {
          send({
            type: "message_start",
            message: {
              id: "msg_matrix_s1",
              type: "message",
              role: "assistant",
              model: String(body.model ?? "claude-sonnet-4-6"),
              content: [],
              stop_reason: null,
              stop_sequence: null,
              usage: { input_tokens: 20, output_tokens: 1 },
            },
          });
          send({ type: "content_block_start", index: 0, content_block: { type: "text", text: "" } });
          if (prefix) send(delta(prefix));
        }, (send) => {
          send(delta(text));
          send({ type: "content_block_stop", index: 0 });
          send({
            type: "message_delta",
            delta: { stop_reason: "end_turn", stop_sequence: null },
            usage: { output_tokens: 12 },
          });
          send({ type: "message_stop" });
        });
      }

      return new Response("not found", { status: 404 });
    },
  });

  const port = server.port ?? 0;
  const origin = `http://127.0.0.1:${port}`;
  const ready: InCellMockReady = {
    port,
    origin,
    latestUrl: `${origin}/latest`,
    versionUrl: `${origin}/v${manifest.gatewayVersion}`,
    previousUrl: `${origin}/v${manifest.previousVersion}`,
    brokenVersion,
    brokenUrl: `${origin}/v${brokenVersion}`,
    ...(manifest.candidateVersion && { candidateUrl: `${origin}/v${manifest.candidateVersion}` }),
    chatBaseUrl: `${origin}/chat`,
    responsesBaseUrl: `${origin}/responses`,
    anthropicBaseUrl: `${origin}/anthropic`,
  };
  mkdirSync(dirname(manifest.readyFile), { recursive: true });
  writeFileSync(manifest.readyFile, JSON.stringify(ready, null, 2) + "\n");

  return {
    ready,
    stop() {
      server.stop(true);
    },
  };
}

// CLI mode so a shell or bwrap cell script can launch `bun in-cell-mocks.ts <manifest.json>` as a background service.
if (import.meta.main) {
  const manifestPath = process.argv[2];
  if (!manifestPath) {
    console.error("usage: bun in-cell-mocks.ts <manifest.json>");
    process.exit(2);
  }
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8")) as InCellMockManifest;
  const started = await startInCellMocks(manifest);
  const shutdown = () => {
    started.stop();
    process.exit(0);
  };
  process.on("SIGTERM", shutdown);
  process.on("SIGINT", shutdown);
  // Stay alive until signaled or parent namespace exits.
  await new Promise(() => {});
}
