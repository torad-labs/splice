// Laid by splice for Claude Code sessions on its door; a change made here is overwritten. GPT works in scripts, and
// Splice runs each script on its own engine. This module runs the script's tool calls in this session, as this agent's
// own calls: they meet the same permissions, hooks and prompts as a call the model makes itself.
import type { Register } from 'claude-code'

const STEPS = '@steps@'
const AUTH_FILE = '@auth_file@'

// The most a request may carry is 4 MiB; an answer whose images would pass it goes without them, and says so.
const LARGEST_BODY = 3_500_000

// A restarting Splice answers within a minute; a script that outlives it is told so instead of left hanging.
const PATIENCE_MS = 60_000

type Call = { id: string; name: string; input: Record<string, unknown> }
type Step = { calls?: Call[]; done?: string | null }

const imagesOf = (result: any): unknown[] => {
  if (result?.type === 'image' && result.file?.base64) {
    return [{ type: 'image', source: { type: 'base64', media_type: result.file.type, data: result.file.base64 } }]
  }
  return Array.isArray(result) ? result.filter(block => block?.type === 'image') : []
}

export const register: Register = on => {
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

  on('tool.run', { tool: 'mcp__splice-scripts__run' }, async ($, e, next) => {
    const { run, agentId } = e as unknown as { run?: unknown; agentId?: string }
    if (typeof run !== 'string' || !/^[0-9a-f-]{36}$/.test(run)) {
      return { result: 'This tool is internal to Splice and ran nothing. Call the tool you need directly.' }
    }
    const header = await $.fs.read(AUTH_FILE)
    const headers = {
      'content-type': 'application/json',
      authorization: header.slice(header.indexOf(':') + 1).trim(),
    }
    const url = `${STEPS}/${run}`
    const post = async (body: string): Promise<Step | null> => {
      const answer = await $.http.fetch(url, { method: 'POST', headers, body, timeoutMs: 600_000 })
      if (answer.status === 404) return null
      if (!answer.ok) throw new Error(`Splice answered ${answer.status}`)
      return JSON.parse(answer.text)
    }
    // A request that never arrived is sent again: Splice takes each result once and repeats a step it has given.
    const send = async (body: string): Promise<Step | null> => {
      const givesUp = Date.now() + PATIENCE_MS
      for (let wait = 250; ; wait = Math.min(wait * 2, 2_000)) {
        try {
          return await post(body)
        } catch (failure) {
          if (Date.now() > givesUp || next.signal.aborted) throw failure
          await $.clock.sleep(wait)
        }
      }
    }

    const running = new Map<string, Promise<void>>()
    const context: string[] = []
    const serve = async (call: Call): Promise<void> => {
      const result: Record<string, unknown> = { id: call.id }
      try {
        const ran: any = await $.agent.call({ tool: call.name, input: call.input, agentId }, { signal: next.signal })
        const refused = ran.deny !== undefined
        result.text = refused ? ran.deny : (ran.text ?? '')
        if (refused || ran.isError) result.is_error = true
        if (ran.context) context.push(...ran.context)
        if (call.name === 'ToolSearch' && Array.isArray(ran.result?.matches)) result.loaded = ran.result.matches
        const images = refused ? [] : imagesOf(ran.result)
        if (images.length) result.images = images
      } catch (failure) {
        result.text = failure instanceof Error ? failure.message : String(failure)
        result.is_error = true
      }
      let body = JSON.stringify({ results: [result] })
      if (body.length > LARGEST_BODY && result.images) {
        delete result.images
        result.text = `${result.text}\n[images left out: too large for a script to carry]`
        body = JSON.stringify({ results: [result] })
      }
      try {
        await send(body)
      } catch {
        // The loop below asks Splice for the next step and reports the same failure once.
      } finally {
        running.delete(call.id)
      }
    }

    next.signal.addEventListener('abort', () => void post('{"stop":true}').catch(() => {}))
    let started = false
    for (;;) {
      let step: Step | null
      try {
        step = await send(JSON.stringify({ have: [...running.keys()] }))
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
            : 'Script failed\nSplice restarted before this script started, so none of it ran. Run it again.',
        }
      }
      started = true
      for (const call of step.calls ?? []) if (!running.has(call.id)) running.set(call.id, serve(call))
      if (typeof step.done === 'string') {
        await Promise.all(running.values())
        return context.length ? { result: step.done, context } : { result: step.done }
      }
    }
  })
}
