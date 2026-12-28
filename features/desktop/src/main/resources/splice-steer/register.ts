// Laid by splice for Claude Desktop project chats; a change made here is overwritten.
// Holds one long-poll request to Splice's signed steering mailbox while a turn is running,
// and submits each verified message as the user (`asUser: true, wait: false`).
import type { Register } from 'claude-code'

const MAILBOX = '@mailbox@'
const AUTH_FILE = '@auth_file@'

const sessionIdFromPath = (transcriptPath: unknown): string | null => {
  if (typeof transcriptPath !== 'string' || !transcriptPath) return null
  const slash = Math.max(transcriptPath.lastIndexOf('/'), transcriptPath.lastIndexOf('\\'))
  const base = slash >= 0 ? transcriptPath.slice(slash + 1) : transcriptPath
  return base.endsWith('.jsonl') ? base.slice(0, -6) : base
}

export const register: Register = on => {
  let active = false
  let generation = 0
  let sessionId: string | null = null

  const runLoop = async (
    fetchFn: (url: string, init: Record<string, unknown>) => Promise<{ status: number; ok: boolean; text: string }>,
    readAuth: () => Promise<string>,
    sleepFn: (ms: number) => Promise<void>,
    submitFn: (opts: { text: string; asUser: true; wait: false }) => Promise<unknown>,
    myGen: number,
  ) => {
    let backoffMs = 250
    while (active && generation === myGen && sessionId) {
      try {
        const header = await readAuth()
        const auth = header.slice(header.indexOf(':') + 1).trim()
        const url = `${MAILBOX}/next?session=${encodeURIComponent(sessionId)}`
        const resp = await fetchFn(url, {
          method: 'GET',
          headers: { authorization: auth },
          timeoutMs: 35_000,
        })
        if (!active || generation !== myGen) return
        if (resp.status === 200) {
          backoffMs = 250
          const payload = JSON.parse(resp.text) as { id?: string; text?: string }
          if (typeof payload.text === 'string' && payload.text.length > 0) {
            void submitFn({ text: payload.text, asUser: true, wait: false })
          }
          continue
        }
        if (resp.status === 204) {
          backoffMs = 250
          continue
        }
        await sleepFn(backoffMs)
        backoffMs = Math.min(backoffMs * 2, 2_000)
      } catch {
        if (!active || generation !== myGen) return
        await sleepFn(backoffMs)
        backoffMs = Math.min(backoffMs * 2, 2_000)
      }
    }
  }

  on('session.start', async ($, e, next) => {
    const answer = await next(e)
    const info = (await $.session.info()) as { transcriptPath?: string; state?: { status?: string } }
    sessionId = sessionIdFromPath(info?.transcriptPath)
    if (sessionId && info?.state?.status === 'busy') {
      active = true
      const myGen = ++generation
      void runLoop(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        ms => $.clock.sleep(ms),
        opts => $.prompt.submit(opts),
        myGen,
      )
    }
    return answer
  })

  on('turn.start', async ($, e, next) => {
    if (!sessionId) {
      const info = (await $.session.info()) as { transcriptPath?: string }
      sessionId = sessionIdFromPath(info?.transcriptPath)
    }
    if (sessionId && !active) {
      active = true
      const myGen = ++generation
      void runLoop(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        ms => $.clock.sleep(ms),
        opts => $.prompt.submit(opts),
        myGen,
      )
    }
    return next(e)
  })

  on('turn.complete', async (_, e, next) => {
    active = false
    generation++
    return next(e)
  })
}
