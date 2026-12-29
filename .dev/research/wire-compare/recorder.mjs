#!/usr/bin/env node
// Wire recorder: stands in for chatgpt.com/backend-api so we can see EXACTLY what a client sends.
// Records method+path+headers+body to <outdir>/<label>-NNN.json, then answers with a minimal but
// VALID Responses SSE stream so the client completes its turn and shows us a whole conversation
// rather than one aborted request.
//
// A capture holds the client's whole conversation, so its folder and files are readable by you alone: a new private
// folder per run, or the one OUT names. Credential headers are recorded as "<redacted>" unless RAW_CREDENTIALS=1.
import http from 'node:http';
import { writeFileSync, mkdirSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const PORT = Number(process.env.PORT || 8899);
const OUT = process.env.OUT || mkdtempSync(join(tmpdir(), 'wire-capture-'));
const LABEL = process.env.LABEL || 'req';
const RAW_CREDENTIALS = process.env.RAW_CREDENTIALS === '1';
const CREDENTIAL_HEADERS = ['authorization', 'proxy-authorization', 'cookie', 'x-api-key'];
mkdirSync(OUT, { recursive: true, mode: 0o700 });
let n = 0;

const recordedHeaders = (headers) => RAW_CREDENTIALS ? headers : Object.fromEntries(
  Object.entries(headers).map(([name, value]) => [name, CREDENTIAL_HEADERS.includes(name) ? '<redacted>' : value]),
);

const SSE = (id) => [
  `event: response.created\ndata: ${JSON.stringify({ type: 'response.created', response: { id, status: 'in_progress' } })}\n\n`,
  `event: response.output_text.delta\ndata: ${JSON.stringify({ type: 'response.output_text.delta', delta: 'ok' })}\n\n`,
  `event: response.completed\ndata: ${JSON.stringify({ type: 'response.completed', response: { id, status: 'completed', output: [{ type: 'message', role: 'assistant', content: [{ type: 'output_text', text: 'ok' }] }], usage: { input_tokens: 10, output_tokens: 1 } } })}\n\n`,
].join('');

http.createServer((req, res) => {
  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    // Bodies may be COMPRESSED (codex sends content-encoding: zstd), so keep the raw bytes
    // verbatim in a sidecar and only attempt JSON on the decoded text. Reading a zstd frame as
    // utf-8 corrupts it irrecoverably — that mistake cost one capture round.
    const buf = Buffer.concat(chunks);
    const enc = (req.headers['content-encoding'] || '').toLowerCase();
    let body = null;
    if (!enc) { const t = buf.toString('utf8'); try { body = JSON.parse(t); } catch { body = t; } }
    const seq = ++n;
    const stem = `${LABEL}-${String(seq).padStart(3, '0')}`;
    if (buf.length) writeFileSync(join(OUT, `${stem}.bin`), buf, { mode: 0o600 });
    const rec = { seq, method: req.method, url: req.url, headers: recordedHeaders(req.headers), encoding: enc || null, bodyBytes: buf.length, body };
    const f = join(OUT, `${stem}.json`);
    writeFileSync(f, JSON.stringify(rec, null, 2), { mode: 0o600 });
    console.error(`[rec] ${req.method} ${req.url} -> ${stem} (${buf.length}b ${enc || 'identity'})`);

    if (req.url.includes('/responses')) {
      res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
      res.end(SSE(`resp_${n}`));
    } else {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end('{}');
    }
  });
}).listen(PORT, '127.0.0.1', () => console.error(`[rec] listening :${PORT} -> ${OUT}`));
