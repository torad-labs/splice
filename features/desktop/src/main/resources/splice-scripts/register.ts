// Laid by splice for Claude Code sessions on its door; a change made here is overwritten. GPT works in scripts, and
// Splice runs each script on its own engine. This module runs the script's tool calls in this session, as this agent's
// own calls: they meet the same permissions, hooks and prompts as a call the model makes itself.
import type { Register } from 'claude-code'

const STEPS = '@steps@'
const AUTH_FILE = '@auth_file@'

// The most a request may carry is 4 MiB; an answer whose images, documents or text would pass it is trimmed to fit, and
// says so.
const LARGEST_BODY = 3_500_000
const TRUNCATED_OUTPUT = '\n[output truncated: too large for a script to carry]'
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: false })
const utf8Bytes = (text: string): number => encoder.encode(text).byteLength

class RejectedBody extends Error {
  constructor(readonly status: number) {
    super(`Splice answered ${status}`)
  }
}

const fitResultBody = (result: Record<string, unknown>): string => {
  let body = JSON.stringify({ results: [result] })
  if (utf8Bytes(body) > LARGEST_BODY && result.images) {
    const kinds = [...new Set((result.images as Media[]).map(block => `${block.type}s`))].join(' and ')
    delete result.images
    result.text = `${result.text}\n[${kinds} left out: too large for a script to carry]`
    body = JSON.stringify({ results: [result] })
  }
  if (utf8Bytes(body) <= LARGEST_BODY) return body
  const fullText = String(result.text ?? '')
  result.text = TRUNCATED_OUTPUT
  const shellBytes = utf8Bytes(JSON.stringify({ results: [result] }))
  const budget = Math.max(0, LARGEST_BODY - shellBytes)
  // JSON escaping can expand control chars up to 6x, so shrink until the serialized JSON envelope fits LARGEST_BODY.
  let encoded = encoder.encode(fullText).subarray(0, budget)
  for (;;) {
    while (encoded.length > 0 && (encoded[encoded.length - 1]! & 0xc0) === 0x80) {
      encoded = encoded.subarray(0, encoded.length - 1)
    }
    if (encoded.length > 0 && encoded[encoded.length - 1]! >= 0xc0) {
      const lead = encoded[encoded.length - 1]!
      const need = lead >= 0xf0 ? 4 : lead >= 0xe0 ? 3 : 2
      if (need > 1) encoded = encoded.subarray(0, encoded.length - 1)
    }
    result.text = `${decoder.decode(encoded)}${TRUNCATED_OUTPUT}`
    body = JSON.stringify({ results: [result] })
    if (utf8Bytes(body) <= LARGEST_BODY || encoded.length === 0) return body
    const over = utf8Bytes(body) - LARGEST_BODY
    encoded = encoded.subarray(0, Math.max(0, encoded.length - Math.max(over, 1024)))
  }
}

// A restarting Splice answers within a minute; a script that waits longer is told so instead of left hanging. Only the
// pauses between tries count, since a request for the next step may itself last minutes before it is cut off.
const PATIENCE_MS = 60_000

type Call = { id: string; name: string; input: Record<string, unknown> }
type Step = { calls?: Call[]; done?: string | null }

type Media = { type: 'image' | 'document'; source?: unknown }
const media = (type: Media['type'], media_type: string, data: string): Media => ({
  type,
  source: { type: 'base64', media_type, data },
})

// A page Claude Code could not render has no bytes; the call's text already names it and says why.
type Page = { base64: string; mediaType: string }

// What a call read besides text, as the content blocks the model would get had it made the call itself.
const mediaOf = (result: any, pages: Map<string, Page[]>): Media[] => {
  if (result?.type === 'image' && result.file?.base64) return [media('image', result.file.type, result.file.base64)]
  if (result?.type === 'pdf') return [media('document', 'application/pdf', result.file.base64)]
  if (result?.type === 'parts') {
    const read = pages.get(result.file.outputDir)!
    pages.delete(result.file.outputDir)
    return read.filter(page => page.base64).map(page => media('image', page.mediaType, page.base64))
  }
  return Array.isArray(result) ? result.filter(block => block?.type === 'image' || block?.type === 'document') : []
}

const TOOL = 'mcp__splice-scripts__run'

// Claude Code skips a hook for every call made inside it. A script that starts an agent holds its hook until that agent
// is done, and the agent works in scripts too: each level needs a hook still free.
const NESTED_SCRIPTS = 16

// What a terminal shows for a script: the calls it made, in order, and the diff of each file it edited.
type Shown = { title: string; about: string; state: 'running' | 'done' | 'failed' | 'retrying delivery'; diff: string; more: number }
type Receipt = { body: string; seen: Shown; failed: boolean }
type Hunk = { oldStart: number; newStart: number; lines: string[] }
const MOST_LINES = 24
const MOST_SCRIPTS = 200

const oneLine = (text: unknown): string => String(text ?? '').replace(/\s+/g, ' ').trim()

const show = (call: Call): Shown => {
  const { file_path, notebook_path, path, description, command, pattern, url, query, prompt } = call.input
  const about = file_path ?? notebook_path ?? description ?? command ?? pattern ?? url ?? query ?? path ?? prompt
  // An MCP tool is named mcp__<server>__<tool>; the last part says what it does.
  const title = call.name.startsWith('mcp__') ? call.name.split('__').slice(2).join('__') : call.name
  return { title, about: oneLine(about), state: 'running', diff: '', more: 0 }
}

const diffOf = (result: any): { diff: string; more: number } => {
  const hunks: Hunk[] = Array.isArray(result?.structuredPatch) ? result.structuredPatch : []
  let room = MOST_LINES
  let diff = ''
  let more = 0
  for (const { oldStart, newStart, lines } of hunks) {
    const kept = lines.slice(0, room)
    room -= kept.length
    more += lines.length - kept.length
    const count = (mark: string) => kept.filter(line => line.startsWith(mark) || line.startsWith(' ')).length
    if (kept.length) diff += `@@ -${oldStart},${count('-')} +${newStart},${count('+')} @@\n${kept.join('\n')}\n`
  }
  return { diff, more }
}

export const register: Register = on => {
  const scripts = new Map<string, Shown[]>()

  // Claude Code holds a PDF's page images only while the Read runs: the answer a script's call gets names their folder
  // alone. Each script's own Read hands them over here, by that folder.
  const pages = new Map<string, Page[]>()
  on('tool.run', { tool: 'Read' }, async (_, e, next) => {
    const ran: any = await next(e)
    if (next.origin.plugin === 'splice-scripts' && ran.result?.type === 'parts') {
      pages.set(ran.result.file.outputDir, ran.result.pages)
    }
    return ran
  })

  on('session.start', async ($, e, next) => {
    await $.tool.register({
      name: 'run',
      description: 'Internal to Splice, which fills this call in itself. Never call it.',
      isDeferred: false,
      runsCode: true,
      inputSchema: {
        type: 'object',
        properties: { run: { type: 'string' }, source: { type: 'string' }, wait: { type: 'string' } },
        required: ['run'],
      },
    })
    return next(e)
  })

  for (let level = 0; level < NESTED_SCRIPTS; level++) on('tool.run', { tool: TOOL }, async ($, e, next) => {
    const { run, agentId, tool_use_id: row } = e as unknown as { run?: unknown; agentId?: string; tool_use_id: string }
    if (typeof run !== 'string' || !/^[0-9a-f-]{36}$/.test(run)) {
      return { result: 'This tool is internal to Splice and ran nothing. Call the tool you need directly.' }
    }
    const url = `${STEPS}/${run}`
    const post = async (body: string): Promise<Step | null> => {
      const header = await $.fs.read(AUTH_FILE)
      const headers = {
        'content-type': 'application/json',
        authorization: header.slice(header.indexOf(':') + 1).trim(),
      }
      const answer = await $.http.fetch(url, { method: 'POST', headers, body, timeoutMs: 600_000 })
      if (answer.status === 404) return null
      if (answer.status === 400 || answer.status === 413 || answer.status === 422) {
        throw new RejectedBody(answer.status)
      }
      if (!answer.ok) throw new Error(`Splice answered ${answer.status}`)
      return JSON.parse(answer.text)
    }
    // A request that never arrived is sent again: Splice takes each result once and repeats a step it has given.
    const send = async (body: string): Promise<Step | null> => {
      let waited = 0
      for (let wait = 250; ; wait = Math.min(wait * 2, 2_000)) {
        try {
          return await post(body)
        } catch (failure) {
          if (failure instanceof RejectedBody || waited >= PATIENCE_MS || next.signal.aborted) throw failure
          await $.clock.sleep(wait)
          waited += wait
        }
      }
    }

    const shown: Shown[] = []
    scripts.set(row, shown)
    for (const old of scripts.keys()) {
      if (scripts.size <= MOST_SCRIPTS) break
      scripts.delete(old)
    }

    // This tag distinguishes a retried poll from a different invocation after a client closed.
    // It is not a credential. Every request is still authenticated above.
    const delivery = `${row}-${Math.random().toString(36).slice(2)}-${Math.random().toString(36).slice(2)}`
    const running = new Map<string, Promise<void>>()
    const receipts = new Map<string, Receipt>()
    const context: string[] = []
    const execute = async (call: Call): Promise<Receipt> => {
      const result: Record<string, unknown> = { id: call.id }
      const seen = show(call)
      shown.push(seen)
      $.ui.invalidate('ui.render')
      try {
        const ran: any = await $.agent.call({ tool: call.name, input: call.input, agentId }, { signal: next.signal })
        const refused = ran.deny !== undefined
        result.text = refused ? ran.deny : (ran.text ?? '')
        if (refused || ran.isError) result.is_error = true
        if (ran.context) context.push(...ran.context)
        if (call.name === 'ToolSearch' && Array.isArray(ran.result?.matches)) result.loaded = ran.result.matches
        const images = refused ? [] : mediaOf(ran.result, pages)
        if (images.length) result.images = images
        if (!result.is_error) Object.assign(seen, diffOf(ran.result))
      } catch (failure) {
        result.text = failure instanceof Error ? failure.message : String(failure)
        result.is_error = true
      }
      try {
        return { body: fitResultBody(result), seen, failed: !!result.is_error }
      } catch {
        // A plugin can return a value that JSON cannot encode after the action has already run.
        const text = 'The tool returned an unreadable result. Check the effect before repeating the action.'
        return { body: JSON.stringify({ results: [{ id: call.id, is_error: true, text }] }), seen, failed: true }
      }
    }

    const deliver = async (call: Call): Promise<void> => {
      // Once an effect has happened, a repeated id can only request its saved output.
      const receipt = receipts.get(call.id) ?? await execute(call)
      receipts.set(call.id, receipt)
      try {
        try {
          if (await send(receipt.body) === null) return
        } catch (failure) {
          if (!(failure instanceof RejectedBody)) throw failure
          receipt.failed = true
          receipt.body = JSON.stringify({
            results: [{
              id: call.id,
              is_error: true,
              text: `Tool output could not be delivered to Splice (HTTP ${failure.status}).`,
            }],
          })
          if (await send(receipt.body) === null) return
        }
        receipts.delete(call.id)
        receipt.seen.state = receipt.failed ? 'failed' : 'done'
      } catch (failure) {
        // A poll without this id asks Splice whether it still needs the answer. If Splice
        // accepted it and only its acknowledgement was lost, it will not ask for it again.
        receipt.seen.state = 'retrying delivery'
        if (failure instanceof RejectedBody && !next.signal.aborted) await $.clock.sleep(2_000)
      } finally {
        $.ui.invalidate('ui.render')
      }
    }

    next.signal.addEventListener('abort', () => void post('{"stop":true}').catch(() => {}))
    let started = false
    for (;;) {
      let step: Step | null
      try {
        step = await send(JSON.stringify({ delivery, have: [...running.keys()] }))
      } catch {
        return {
          result: next.signal.aborted
            ? 'Script stopped'
            : 'Script failed\nSplice could not be reached for a minute. Steps the script had already taken stand, and ' +
              'it was not run again.',
        }
      }
      if (next.signal.aborted) return { result: 'Script stopped' }
      if (step === null) {
        return {
          result: started
            ? 'Script failed\nSplice restarted while this script ran. Steps it had already taken stand, values saved ' +
              'with store() are lost, and the script was not run again.'
            : 'Script failed\nSplice no longer has this run. Check for earlier effects before starting another script.',
        }
      }
      started = true
      for (const call of step.calls ?? []) {
        if (!running.has(call.id)) running.set(call.id, deliver(call).finally(() => running.delete(call.id)))
      }
      if (typeof step.done === 'string') {
        await Promise.all(running.values())
        // The run finished, so any missing acknowledgement came after Splice took its result.
        for (const { seen, failed } of receipts.values()) seen.state = failed ? 'failed' : 'done'
        $.ui.invalidate('ui.render')
        return context.length ? { result: step.done, context } : { result: step.done }
      }
    }
  })

  // Claude Code would show the script as one line of escaped JSON. Desktop draws its own row.
  on('ui.render', { component: 'ToolUse' }, async ($, e, next) => {
    const { tool, tool_use_id: row, input, isExpanded, isRunning, isErrored } = e.props
    if (tool !== TOOL || e.surface !== 'terminal') return next(e)
    const { Box, Text, Code } = $.ui.resolve(e)
    const steps = scripts.get(row) ?? []
    const count = steps.length === 1 ? '1 step' : `${steps.length} steps`
    const about = [isRunning ? 'running' : '', steps.length ? count : ''].filter(Boolean).join(', ')
    const source = (input as { source?: unknown } | undefined)?.source
    return h(
      Box,
      { flexDirection: 'column' },
      h(Text, null, h(Text, { color: isErrored ? 'error' : isRunning ? 'inactive' : 'success' }, '● '), h(Text, { bold: true }, 'Script'), h(Text, { dimColor: true }, about && `  ${about}`)),
      isExpanded && typeof source === 'string' ? h(Box, { paddingLeft: 4 }, h(Code, { source: source.trim(), language: 'javascript' })) : null,
      ...steps.map(({ title, about, state, diff, more }) =>
        h(
          Box,
          { flexDirection: 'column', paddingLeft: 2 },
          h(
            Text,
            { wrap: 'truncate-end' },
            h(Text, state === 'failed' ? { color: 'error' } : {}, title),
            h(Text, { dimColor: true }, `  ${about}`),
            state === 'done' ? null : h(Text, state === 'failed' ? { color: 'error' } : { dimColor: true }, `  ${state}`),
          ),
          diff ? h(Box, { paddingLeft: 2 }, h(Code, { source: diff, format: 'diff' })) : null,
          more ? h(Text, { dimColor: true }, `  … ${more} more lines`) : null,
        ),
      ),
    )
  })
}
