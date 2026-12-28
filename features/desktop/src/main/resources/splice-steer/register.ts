// Laid by splice for Claude Desktop project chats; a change made here is overwritten.
// Holds one long-poll request to Splice's signed steering mailbox while the main turn is running,
// submits each verified message as the user (`asUser: true, wait: false`), and reports whether it
// entered the running turn (`entered`) or missed it (`missed`).
import type { Register } from 'claude-code'

const MAILBOX = '@mailbox@'
const AUTH_FILE = '@auth_file@'

const sessionIdFromPath = (transcriptPath: unknown): string | null => {
  if (typeof transcriptPath !== 'string' || !transcriptPath) return null
  const slash = Math.max(transcriptPath.lastIndexOf('/'), transcriptPath.lastIndexOf('\\'))
  const base = slash >= 0 ? transcriptPath.slice(slash + 1) : transcriptPath
  return base.endsWith('.jsonl') ? base.slice(0, -6) : base
}

type FetchFn = (
  url: string,
  init: Record<string, unknown>,
) => Promise<{ status: number; ok: boolean; text: string }>
type ReadAuthFn = () => Promise<string>
type SleepFn = (ms: number) => Promise<void>
type SubmitFn = (opts: { text: string; asUser: true; wait: false }) => Promise<unknown>

export const register: Register = on => {
  let activeTurnId: string | null = null
  let generation = 0
  let sessionId: string | null = null
  const inFlight = new Map<string, string>()

  const authHeader = async (readAuth: ReadAuthFn): Promise<string> => {
    const header = await readAuth()
    return header.slice(header.indexOf(':') + 1).trim()
  }

  const sendReceipt = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    id: string,
    status: 'entered' | 'missed',
  ) => {
    try {
      const auth = await authHeader(readAuth)
      await fetchFn(`${MAILBOX}/receipt`, {
        method: 'POST',
        headers: { authorization: auth, 'content-type': 'application/json' },
        body: JSON.stringify({ id, status }),
        timeoutMs: 5_000,
      })
    } catch {
      // Splice marks unconfirmed `handed` entries as `unknown` after its grace timeout.
    }
  }

  const notifyIdle = async (fetchFn: FetchFn, readAuth: ReadAuthFn, sess: string) => {
    try {
      const auth = await authHeader(readAuth)
      await fetchFn(`${MAILBOX}/idle?session=${encodeURIComponent(sess)}`, {
        method: 'POST',
        headers: { authorization: auth },
        timeoutMs: 5_000,
      })
    } catch {
      // Best-effort waiter cancellation; any raced delivery still checks `activeTurnId`.
    }
  }

  const deliverOne = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    submitFn: SubmitFn,
    id: string,
    text: string,
  ) => {
    const myTurn = activeTurnId
    if (!myTurn) {
      await sendReceipt(fetchFn, readAuth, id, 'missed')
      return
    }
    inFlight.set(id, myTurn)
    try {
      await submitFn({ text, asUser: true, wait: false })
      const stillPending = inFlight.delete(id)
      if (!stillPending) return
      const outcome = activeTurnId === myTurn ? 'entered' : 'missed'
      await sendReceipt(fetchFn, readAuth, id, outcome)
    } catch {
      const stillPending = inFlight.delete(id)
      if (stillPending) await sendReceipt(fetchFn, readAuth, id, 'missed')
    }
  }

  const runLoop = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    sleepFn: SleepFn,
    submitFn: SubmitFn,
    myGen: number,
  ) => {
    let backoffMs = 250
    while (activeTurnId !== null && generation === myGen && sessionId) {
      try {
        const auth = await authHeader(readAuth)
        const url = `${MAILBOX}/next?session=${encodeURIComponent(sessionId)}`
        const resp = await fetchFn(url, {
          method: 'GET',
          headers: { authorization: auth },
          timeoutMs: 35_000,
        })
        if (resp.status === 200) {
          backoffMs = 250
          const payload = JSON.parse(resp.text) as { id?: string; text?: string }
          if (typeof payload.id === 'string' && typeof payload.text === 'string' && payload.text.length > 0) {
            if (activeTurnId === null || generation !== myGen) {
              await sendReceipt(fetchFn, readAuth, payload.id, 'missed')
              return
            }
            void deliverOne(fetchFn, readAuth, submitFn, payload.id, payload.text)
          }
          continue
        }
        if (activeTurnId === null || generation !== myGen) return
        if (resp.status === 204) {
          backoffMs = 250
          continue
        }
        await sleepFn(backoffMs)
        backoffMs = Math.min(backoffMs * 2, 2_000)
      } catch {
        if (activeTurnId === null || generation !== myGen) return
        await sleepFn(backoffMs)
        backoffMs = Math.min(backoffMs * 2, 2_000)
      }
    }
  }

  on('session.start', async ($, e, next) => {
    const answer = await next(e)
    const info = (await $.session.info()) as { transcriptPath?: string; state?: { status?: string } }
    sessionId = sessionIdFromPath(info?.transcriptPath)
    if (sessionId && info?.state?.status === 'busy' && activeTurnId === null) {
      activeTurnId = `busy-${Date.now()}`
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
    const ev = e as { agentId?: string; turnId?: string }
    if (ev?.agentId) return next(e)
    if (!sessionId) {
      const info = (await $.session.info()) as { transcriptPath?: string }
      sessionId = sessionIdFromPath(info?.transcriptPath)
    }
    activeTurnId = ev?.turnId ?? `turn-${Date.now()}`
    if (sessionId) {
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

  on('turn.complete', async ($, e, next) => {
    const ev = e as { agentId?: string }
    if (ev?.agentId) return next(e)
    activeTurnId = null
    generation++
    const missedIds = [...inFlight.keys()]
    inFlight.clear()
    for (const id of missedIds) {
      void sendReceipt(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        id,
        'missed',
      )
    }
    if (sessionId) {
      void notifyIdle(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        sessionId,
      )
    }
    return next(e)
  })
}
