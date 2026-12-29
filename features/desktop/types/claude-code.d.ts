// The parts of the `claude-code` module used by splice-scripts and splice-steer, as Claude Code 2.1.358
// declares them. The client brings the full module with it; this copy only lets the gate check ours.
declare module 'claude-code' {
  type Answer = { result: unknown; context?: readonly string[] }
  type Ran = {
    deny?: string
    result?: unknown
    text?: string
    isError?: boolean
    context?: readonly string[]
  }
  type SessionInfo = { transcriptPath?: string; promptId?: string; state?: { status?: string } }
  type AgentEvent = { agentId?: string }
  type Engine = {
    session: {
      info(): Promise<SessionInfo>
      id(): Promise<string>
      messages(options: { last: number }): Promise<{ uuid?: string }[]>
    }
    prompt: { submit(options: { text: string; asUser?: true; wait: boolean }): Promise<{ drop?: string }> }
    mcp: {
      call(server: string, tool: string, args: Record<string, unknown>): Promise<{
        isError: boolean
        content: Array<{ type: string; text?: string }>
      }>
    }
    tool: {
      list(): Promise<Array<{ name: string }>>
      register(spec: {
        name: string
        description: string
        inputSchema: Record<string, unknown>
        isDeferred?: boolean
        runsCode?: true
      }): Promise<unknown>
    }
    agent: {
      call(
        args: { tool: string; input: Record<string, unknown>; agentId?: string },
        options?: { signal?: AbortSignal },
      ): Promise<Ran>
    }
    fs: { read(path: string): Promise<string> }
    http: {
      fetch(
        url: string,
        init?: { method?: string; headers?: Record<string, string>; body?: string; timeoutMs?: number },
      ): Promise<{ status: number; ok: boolean; text: string }>
    }
    clock: { sleep(ms: number): Promise<unknown>; after(ms: number, fn: () => void): unknown }
    ui: {
      resolve(e: ToolRow): { Box: Element; Text: Element; Code: Element }
      invalidate(event: 'ui.render'): unknown
    }
  }
  type Element = (props: never) => null
  type ToolRow = {
    surface: 'terminal' | 'desktop' | 'vscode' | 'mobile'
    props: { tool: string; tool_use_id: string; input: unknown; isRunning: boolean; isErrored: boolean; isExpanded?: boolean }
  }
  type Prompt = { origin: { kind: string }; text: string; attachments?: readonly unknown[] }
  type Notice = { message: { type: string; content: { type: string; text?: string }[] } }
  type Next = ((e: unknown) => Promise<unknown>) & { signal: AbortSignal; origin: { plugin: string } }
  export type Register = (on: {
    (event: 'session.start', hook: ($: Engine, e: unknown, next: Next) => unknown): unknown
    (event: 'prompt.submit', hook: ($: Engine, e: Prompt, next: Next) => unknown): unknown
    (event: 'session.append', matcher: { door: 'notice' }, hook: ($: Engine, e: Notice, next: Next) => unknown): unknown
    (event: 'session.append', matcher: { door: 'prompt' }, hook: ($: Engine, e: AgentEvent & { origin: { kind: string }; uuid: string }, next: Next) => unknown): unknown
    (event: 'session.stop', hook: ($: Engine, e: { source?: string }, next: Next) => unknown): unknown
    (event: 'session.state', hook: ($: Engine, e: { status: string; waitingFor?: string }, next: Next) => unknown): unknown
    (event: 'session.end', hook: ($: Engine, e: unknown, next: Next) => unknown): unknown
    (event: 'turn.start', hook: ($: Engine, e: AgentEvent & { turnId: string; text: string }, next: Next) => unknown): unknown
    (event: 'tool.call', hook: ($: Engine, e: AgentEvent, next: Next) => unknown): unknown
    (event: 'turn.complete', hook: ($: Engine, e: AgentEvent & { isAborted?: boolean }, next: Next) => unknown): unknown
    (event: 'tool.run', matcher: { tool: string }, hook: ($: Engine, e: unknown, next: Next) => Promise<Answer>): unknown
    (event: 'ui.render', matcher: { component: 'ToolUse' }, hook: ($: Engine, e: ToolRow, next: Next) => unknown): unknown
  }) => unknown
  global {
    const h: (tag: Element, props: Record<string, unknown> | null, ...children: unknown[]) => unknown
  }
}
