// Laid by splice for Claude Desktop project chats; a change made here is overwritten.
// Holds one long-poll request to Splice's signed steering mailbox while the main turn is running,
// buffers verified messages until a main-chat tool is running (`tool.call` without `agentId`) so
// a subsequent model request is guaranteed, submits via `$.prompt.submit({ text, asUser, wait: false })`,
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
type SleepFn = (ms: number) => Promise<unknown>
type SubmitFn = (opts: { text: string; asUser?: true; wait: false }) => Promise<unknown>
type HeldItem = { id: string; text: string; asUser: boolean; turnId: string }
type ProjectAction = { token: string; thread?: string }

const OWNER_ROUTE = MAILBOX + '/project-owner'
const SENT = 'Sent to the running reply.'
const UNSENT = 'Message not sent. Here is the text: '
const PREFIX = 'Prompt dropped by a hook: '

export const register: Register = on => {
  // HostLoop loads its history before session.start, so check ownership at each SDK submission.
  let active = false
  let ordinal = 0
  let send: (action: string, values?: object) => Promise<string>
  const notices = new Set<string>()

  on('prompt.submit', async ($, e, next) => {
    if (!active || e.origin.kind !== 'sdk') return next(e)
    const id = (await $.session.info()).promptId ?? String(++ordinal)
    const messages = await $.session.messages({ last: 1 })
    const tip = Array.isArray(messages) ? messages[0]?.uuid : undefined
    const route = await send('prompt', { id, tip, text: e.text, attachments: !!e.attachments?.length })
    if (route === 'local' || route === 'other') return next(e)
    const confirmation = route === 'sent' ? SENT : UNSENT + e.text
    notices.add(confirmation)
    return { drop: confirmation }
  })

  // Rewrite only our own consumed prompt. Other hook diagnostics stay intact.
  on('session.append', { door: 'notice' }, (_, e, next) => {
    const row = e.message
    const block = row.content[0]
    if (row.type !== 'system' || row.content.length !== 1 || block?.type !== 'text' ||
        typeof block.text !== 'string' || !block.text.startsWith(PREFIX)) return next(e)
    const text = block.text.slice(PREFIX.length)
    if (!notices.delete(text)) return next(e)
    return next({ ...e, message: { ...row, content: [{ type: 'text', text }] } })
  })

  on('session.stop', async (_, e, next) => {
    if (active && e.source === 'user') await send('stop')
    return next(e)
  })

  on('session.end', async (_, e, next) => {
    if (active) await send('close')
    return next(e)
  })

  let activeTurnId: string | null = null
  let relayTurn = ''
  let carrying = false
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

  // Splice alone chooses a registered thread. This path never carries signed words to the coordinator.
  const project = async (
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    session: string,
    turn: string,
    fields: Record<string, unknown>,
  ): Promise<ProjectAction | null> => {
    const auth = await authHeader(readAuth)
    const response = await fetchFn(`${MAILBOX}/project`, {
      method: 'POST',
      headers: { authorization: auth, 'content-type': 'application/json' },
      body: JSON.stringify({ ...fields, session, turn }),
      timeoutMs: 5_000,
    })
    if (!response.ok) throw new Error(`Project inbox HTTP ${response.status}`)
    return response.status === 200 ? JSON.parse(response.text) : null
  }

  // Only a Project coordinator has this host tool. Its CLI can stay connected between turns.
  // Never submit thread mail to that CLI as a prompt or let a model choose the sender or destination.
  const listenForThreads = (
    turn: string,
    hasTool: () => Promise<boolean>,
    fetchFn: FetchFn,
    readAuth: ReadAuthFn,
    send: (thread: string, message: string) => Promise<{ isError: boolean }>,
    schedule: (ms: number, fn: () => void) => unknown,
  ) => {
    relayTurn = turn
    if (carrying || !sessionId) return
    carrying = true
    const poll = async () => {
      let delay = 2_000
      try {
        const auth = await authHeader(readAuth)
        const source = { session: sessionId, turn: relayTurn }
        const post = (fields: Record<string, unknown>) => fetchFn(`${MAILBOX}/thread`, {
          method: 'POST',
          headers: { authorization: auth, 'content-type': 'application/json' },
          body: JSON.stringify({ ...source, ...fields }),
          timeoutMs: 5_000,
        })
        // Keep each request short: the host may have another SDK input ready while the mod is waiting.
        const response = await post({ timeout_ms: 400 })
        if (response.status === 200) {
          const { id, thread, text } = JSON.parse(response.text)
          const result = await send(thread, text)
          await post({ id, refused: result.isError })
        }
        if (response.ok) delay = 0
      } finally {
        schedule(delay, poll)
      }
    }
    schedule(0, async () => {
      carrying = await hasTool()
      if (carrying) await poll()
    })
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

  const notifyIdle = async (fetchFn: FetchFn, readAuth: ReadAuthFn, sess: string, turn: string) => {
    try {
      const auth = await authHeader(readAuth)
      await fetchFn(`${MAILBOX}/idle?session=${encodeURIComponent(sess)}&turn=${encodeURIComponent(turn)}`, {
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
      await submitFn({ text: item.text, asUser: item.asUser || undefined, wait: false })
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
        await submitNow(fetchFn, readAuth, submitFn, heldQueue.shift()!)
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
        // Splice keeps one waiter for a session: a request for an ended turn would send the next turn's away.
        if (activeTurnId === null || generation !== myGen) return
        const url = `${MAILBOX}/next?session=${encodeURIComponent(sessionId)}&turn=${encodeURIComponent(activeTurnId)}`
        const resp = await fetchFn(url, {
          method: 'GET',
          headers: { authorization: auth },
          timeoutMs: 35_000,
        })
        if (resp.status === 200) {
          backoffMs = 250
          const payload = JSON.parse(resp.text) as { id?: string; text?: string; asUser?: boolean }
          if (typeof payload.id === 'string' && typeof payload.text === 'string' && payload.text.length > 0) {
            const turnId = activeTurnId
            if (turnId === null || generation !== myGen) {
              await sendReceipt(fetchFn, readAuth, payload.id, 'missed')
              return
            }
            heldQueue.push({ id: payload.id, text: payload.text, asUser: payload.asUser === true, turnId })
            if (mainToolDepth > 0) notifyDrain()
            if (payload.id.startsWith('project:')) {
              await project(fetchFn, readAuth, sessionId, turnId, { event: 'ready', token: payload.id })
            }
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

  // Claude Code refuses a module that passes its `$` to a helper declared in here, so each caller hands over functions.
  const startLoops = (fetchFn: FetchFn, readAuth: ReadAuthFn, submitFn: SubmitFn, sleepFn: SleepFn) => {
    const myGen = ++generation
    void runDrainLoop(fetchFn, readAuth, submitFn, myGen)
    void runLoop(fetchFn, readAuth, sleepFn, myGen)
  }

  on('session.start', async ($, e, next) => {
    const answer = await next(e)
    const info = await $.session.info()
    if (info.transcriptPath?.includes('/local-agent-mode-sessions/')) {
      const session = await $.session.id()
      const host = String(Date.now())
      send = async (action, values) => {
        try {
          const header = await $.fs.read(AUTH_FILE)
          const response = await $.http.fetch(OWNER_ROUTE, {
            method: 'POST', timeoutMs: 8_000,
            headers: { authorization: header.slice(header.indexOf(':') + 1).trim(), 'content-type': 'application/json' },
            body: JSON.stringify({ session, host, action, ...values }),
          })
          if (response.ok) return JSON.parse(response.text).route
        } catch {
          // An unreachable gateway cannot authorize a stale local write.
        }
        return 'failed'
      }
      active = true
      active = await send('open', { status: info.state?.status }) !== 'other'
    }
    sessionId = sessionIdFromPath(info?.transcriptPath)
    if (sessionId && info?.state?.status === 'busy' && activeTurnId === null) {
      activeTurnId = `busy-${Date.now()}`
      const fetchFn: FetchFn = (u, init) => $.http.fetch(u, init)
      const readAuth: ReadAuthFn = () => $.fs.read(AUTH_FILE)
      startLoops(fetchFn, readAuth, opts => $.prompt.submit(opts), ms => $.clock.sleep(ms))
      listenForThreads(
        activeTurnId,
        async () => (await $.tool.list()).some(tool => tool.name === 'mcp__session_info__send_message'),
        fetchFn,
        readAuth,
        (thread, message) => $.mcp.call('session_info', 'send_message', { session_id: thread, message }),
        (ms, fn) => $.clock.after(ms, fn),
      )
    }
    return answer
  })

  on('turn.start', async ($, e, next) => {
    if (e?.agentId) return next(e)
    if (!sessionId) {
      const info = await $.session.info()
      sessionId = sessionIdFromPath(info?.transcriptPath)
    }
    activeTurnId = e?.turnId ?? `turn-${Date.now()}`
    mainToolDepth = 0
    if (sessionId) {
      const fetchFn: FetchFn = (u, init) => $.http.fetch(u, init)
      const readAuth: ReadAuthFn = () => $.fs.read(AUTH_FILE)
      startLoops(fetchFn, readAuth, opts => $.prompt.submit(opts), ms => $.clock.sleep(ms))
      listenForThreads(
        activeTurnId,
        async () => (await $.tool.list()).some(tool => tool.name === 'mcp__session_info__send_message'),
        fetchFn,
        readAuth,
        (thread, message) => $.mcp.call('session_info', 'send_message', { session_id: thread, message }),
        (ms, fn) => $.clock.after(ms, fn),
      )
    }
    if (sessionId) {
      const turn = activeTurnId
      const session = sessionId
      const send = (fields: Record<string, unknown>) =>
        project((url, init) => $.http.fetch(url, init), () => $.fs.read(AUTH_FILE), session, turn, fields)
      const notice = e.text.match(/These threads have ended their turns, were stopped, or wait for the user: (local_[0-9a-f-]{36})/)?.[1]
      const restarted = e.text.includes('The app was quit while you were working. Please continue from where you left off.')
      const action = await send({ event: 'start', notice, restarted })
      if (action && activeTurnId === turn) {
        const { thread, token } = action
        const message = 'Phone inbox: ' + token
        const brief = 'Keeps this project reachable from your phone.\n' + message
        const response = thread
          ? await $.mcp.call('session_info', 'send_message', { session_id: thread, message })
          : await $.mcp.call('session_info', 'start_thread', { title: 'Phone messages (automatic)', brief })
        const block = response.content[0]
        const started = block?.type === 'text' ? block.text?.match(/^Started (local_[0-9a-f-]{36})$/)?.[1] : undefined
        await send({ event: 'result', token, thread: thread ?? started, failed: response.isError })
      }
    }
    return next(e)
  })

  on('session.state', async ($, e, next) => {
    if (active) await send('state', { status: e.status })
    const result = await next(e)
    if (sessionId && activeTurnId) {
      const event = e.waitingFor === 'permission prompt' ? 'permission' : 'clear'
      await project((url, init) => $.http.fetch(url, init), () => $.fs.read(AUTH_FILE), sessionId, activeTurnId, { event })
    }
    return result
  })

  on('tool.call', async ($, e, next) => {
    if (e?.agentId) return next(e)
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
    if (e?.agentId) return next(e)
    const aborted = e?.isAborted === true
    const ended = activeTurnId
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
    if (sessionId && ended) {
      void notifyIdle(
        (u, init) => $.http.fetch(u, init),
        () => $.fs.read(AUTH_FILE),
        sessionId,
        ended,
      )
    }
    const result = await next(e)
    if (sessionId && ended) {
      const send = (fields: Record<string, unknown>) =>
        project((url, init) => $.http.fetch(url, init), () => $.fs.read(AUTH_FILE), sessionId!, ended, fields)
      const action = await send({ event: aborted ? 'abort' : 'finish' })
      if (action?.thread && !aborted) {
        const response = await $.mcp.call('session_info', 'send_message', {
          session_id: action.thread,
          message: 'Phone inbox: ' + action.token,
        })
        await send({ event: 'result', token: action.token, failed: response.isError })
      }
    }
    return result
  })
}
