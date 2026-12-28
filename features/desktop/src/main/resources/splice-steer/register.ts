// Laid by splice for Claude Desktop project chats; a change made here is overwritten.
// Holds one long-poll request to Splice's signed steering mailbox while the main turn is running,
// buffers verified messages until a main-chat tool is running (`tool.call` without `agentId`) so
// a subsequent model request is guaranteed, submits via `$.prompt.submit({ text, asUser: true, wait: false })`,
// and reports `entered`, `missed`, or `unknown` to Splice.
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
type HeldItem = { id: string; text: string; turnId: string }

export const register: Register = on => {
  let activeTurnId: string | null = null
  let generation = 0
  let sessionId: string | null = null
  let mainToolDepth = 0
  let wakeDrain: (() => void) | null = null
  let drainIdleResolvers: Array<() => void> = []
  const heldQueue: HeldItem[] = []
  const submittedInTurn = new Map<string, string>()
  const awaitingConfirm = new Map<string, string>()

  const notifyDrain = () => {
    const fn = wakeDrain
    wakeDrain = null
    fn?.()
  }

  const notifyDrainIdle = () => {
    const list = drainIdleResolvers.splice(0, drainIdleResolvers.length)
    for (const resolve of list) resolve()
  }

  const waitForDrain = (): Promise<void> =>
    new Promise(resolve => {
      drainIdleResolvers.push(resolve)
    })

  const authHeader = async (readAuth: ReadAuthFn): Promise<string> => {
    const header = await readAuth()
    return header.slice(header.indexOf(':') + 1).trim()
  }

  const sendReceipt = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    id: string,
    status: 'entered' | 'missed' | 'unknown',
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
      // Splice transitions unconfirmed `handed` entries to `unknown` once polls stop.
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

  const submitNow = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    submitFn: SubmitFn,
    item: HeldItem,
  ) => {
    if (activeTurnId !== item.turnId || mainToolDepth <= 0) {
      await sendReceipt(fetchFn, readAuth, item.id, 'missed')
      return
    }
    submittedInTurn.set(item.id, item.turnId)
    try {
      await submitFn({ text: item.text, asUser: true, wait: false })
      const stillTracked = submittedInTurn.delete(item.id)
      if (!stillTracked) return
      if (activeTurnId === item.turnId) {
        // Defer `entered` until either a subsequent tool starts or `turn.complete` ends cleanly
        // (pressing Stop aborts the turn right after `submit` resolves).
        awaitingConfirm.set(item.id, item.turnId)
      } else {
        await sendReceipt(fetchFn, readAuth, item.id, 'unknown')
      }
    } catch {
      const stillTracked = submittedInTurn.delete(item.id)
      if (stillTracked) await sendReceipt(fetchFn, readAuth, item.id, 'unknown')
    }
  }

  const runDrainLoop = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    submitFn: SubmitFn,
    myGen: number,
  ) => {
    while (activeTurnId !== null && generation === myGen) {
      while (mainToolDepth > 0 && activeTurnId !== null && generation === myGen && heldQueue.length > 0) {
        const nextItem = heldQueue.shift()!
        if (nextItem.turnId !== activeTurnId) {
          await sendReceipt(fetchFn, readAuth, nextItem.id, 'missed')
          continue
        }
        await submitNow(fetchFn, readAuth, submitFn, nextItem)
      }
      notifyDrainIdle()
      if (activeTurnId === null || generation !== myGen) return
      await new Promise<void>(resolve => {
        wakeDrain = resolve
      })
    }
  }

  const runLoop = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    sleepFn: SleepFn,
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
            const turnId = activeTurnId
            if (turnId === null || generation !== myGen) {
              await sendReceipt(fetchFn, readAuth, payload.id, 'missed')
              return
            }
            heldQueue.push({ id: payload.id, text: payload.text, turnId })
            if (mainToolDepth > 0) notifyDrain()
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
      const fetchFn: FetchFn = (u, init) => $.http.fetch(u, init)
      const readAuth: ReadAuthFn = () => $.fs.read(AUTH_FILE)
      const submitFn: SubmitFn = opts => $.prompt.submit(opts)
      void runDrainLoop(fetchFn, readAuth, submitFn, myGen)
      void runLoop(fetchFn, readAuth, ms => $.clock.sleep(ms), myGen)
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
    mainToolDepth = 0
    if (sessionId) {
      const myGen = ++generation
      const fetchFn: FetchFn = (u, init) => $.http.fetch(u, init)
      const readAuth: ReadAuthFn = () => $.fs.read(AUTH_FILE)
      const submitFn: SubmitFn = opts => $.prompt.submit(opts)
      void runDrainLoop(fetchFn, readAuth, submitFn, myGen)
      void runLoop(fetchFn, readAuth, ms => $.clock.sleep(ms), myGen)
    }
    return next(e)
  })

  on('tool.call', async ($, e, next) => {
    const ev = e as { agentId?: string }
    if (ev?.agentId) return next(e)
    // A subsequent main-chat tool call proves earlier resolved submits entered the running turn.
    if (awaitingConfirm.size > 0) {
      const confirmed = [...awaitingConfirm.keys()]
      awaitingConfirm.clear()
      for (const id of confirmed) {
        void sendReceipt(
          (u, init) => $.http.fetch(u, init),
          () => $.fs.read(AUTH_FILE),
          id,
          'entered',
        )
      }
    }
    mainToolDepth++
    try {
      const running = next(e)
      if (heldQueue.length > 0 && activeTurnId !== null) {
        const drained = waitForDrain()
        notifyDrain()
        await Promise.race([drained, $.clock.sleep(1_000)])
      }
      return await running
    } finally {
      mainToolDepth = Math.max(0, mainToolDepth - 1)
    }
  })

  on('turn.complete', async ($, e, next) => {
    const ev = e as { agentId?: string; isAborted?: boolean }
    if (ev?.agentId) return next(e)
    const aborted = ev?.isAborted === true
    activeTurnId = null
    mainToolDepth = 0
    generation++
    notifyDrain()
    notifyDrainIdle()
    // Messages still in heldQueue were NEVER submitted to Claude Code -> guaranteed `missed`.
    const neverSubmitted = heldQueue.splice(0, heldQueue.length)
    for (const item of neverSubmitted) {
      void sendReceipt(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        item.id,
        'missed',
      )
    }
    // Messages resolved before turn.complete: `entered` on clean completion, `unknown` if aborted (Stop).
    const resolvedIds = [...awaitingConfirm.keys()]
    awaitingConfirm.clear()
    for (const id of resolvedIds) {
      void sendReceipt(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        id,
        aborted ? 'unknown' : 'entered',
      )
    }
    // Messages still awaiting submit resolution when turn ended -> `unknown`.
    const uncertainIds = [...submittedInTurn.keys()]
    submittedInTurn.clear()
    for (const id of uncertainIds) {
      void sendReceipt(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        id,
        'unknown',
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
