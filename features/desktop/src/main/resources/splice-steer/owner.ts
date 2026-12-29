// Only the managed CLI loads this module. Its inbox is distinct from a running HostLoop's.
import type { Register } from 'claude-code'

const MAILBOX = '@mailbox@'
const AUTH_FILE = '@auth_file@'
const RUNS = '@runs@'

type Item = { id: string; text: string; stop?: boolean }
type Request = (path: string, body?: object) => Promise<{ status: number; text: string }>

export const register: Register = on => {
  let running = false
  let session = ''
  let launch = ''
  let last = ''
  let turn: string | undefined
  let post: (action: string, values?: object) => Promise<void>

  on('session.start', async ($, e, next) => {
    const answer = await next(e)
    session = await $.session.id()
    launch = JSON.parse(await $.fs.read(RUNS + '/' + session + '.json')).launch
    const request: Request = async (path, body) => {
      const header = await $.fs.read(AUTH_FILE)
      return $.http.fetch(MAILBOX + path, {
        method: body ? 'POST' : 'GET', timeoutMs: 35_000,
        headers: { authorization: header.slice(header.indexOf(':') + 1).trim(), 'content-type': 'application/json' },
        ...(body ? { body: JSON.stringify(body) } : {}),
      })
    }
    running = true
    post = async (action, values) => {
      // Across a gateway handover, repeat the receipt, never the prompt.
      while (running) {
        try {
          const r = await request('/project', { action, session, launch, ...values })
          if (r.status === 200) return
        } catch {
          // The listener reconnects to the same port on restart.
        }
        await $.clock.sleep(1_000)
      }
    }
    const listen = async () => {
      while (running) {
        let response
        try {
          // This CLI serializes further SDK input and idle notification behind the fetch.
          // A full 25-second host poll would add 25 seconds to each queued turn.
          response = await request('/next?timeout_ms=400&session=' + encodeURIComponent(launch))
        } catch {
          response = undefined
        }
        if (response?.status === 204) continue
        if (response?.status !== 200) {
          await $.clock.sleep(1_000)
          continue
        }
        const item: Item = JSON.parse(response.text)
        if (item.stop) {
          // The SDK can be waiting on its first token before Seatd has an opener on stdout.
          // Pin both the admission and the CLI turn: a second or late Stop cannot hit a successor.
          const turnId = turn
          if (turnId && item.id === last) {
            try {
              await $.turn.abort({ turnId })
            } catch (error) {
              if (turn === turnId) throw error
            }
          }
          continue
        }
        let status: string
        try {
          // Resolves on entry, even for a delivery absorbed into an existing turn. A new
          // plugin turn wraps the text; matching turn.start by text loses that receipt.
          const result = await $.prompt.submit({ text: item.text, wait: false })
          status = result.drop === undefined ? 'entered' : 'missed'
        } catch {
          status = 'unknown'
        }
        last = item.id
        await post('receipt', { id: item.id, status })
      }
    }
    void listen()
    return answer
  })

  on('turn.start', (_, e, next) => {
    if (!e.agentId) turn = e.turnId
    return next(e)
  })

  on('turn.complete', (_, e, next) => {
    if (!e.agentId && e.turnId === turn) turn = undefined
    return next(e)
  })

  // The CLI keeps the UUID of a user input, including a queued one, on the prompt row.
  on('session.append', { door: 'prompt' }, async (_, e, next) => {
    const answer = await next(e)
    if (running && !e.agentId && e.origin.kind !== 'plugin') {
      last = e.uuid
      await post('receipt', { id: e.uuid, status: 'entered' })
    }
    return answer
  })

  on('session.state', async ($, e, next) => {
    const answer = await next(e)
    if (running && e.status === 'idle' && last) {
      const admitted = last
      const messages = await $.session.messages({ last: 1 })
      const tip = Array.isArray(messages) ? messages[0]?.uuid : undefined
      void post('idle', { tip, last: admitted })
    }
    return answer
  })

  on('session.end', (_, e, next) => {
    running = false
    return next(e)
  })
}
