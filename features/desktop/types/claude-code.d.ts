// The parts of Claude Code's own `claude-code` module that splice-scripts/register.ts uses, as Claude Code 2.1.354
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
  type Engine = {
    tool: {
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
    clock: { sleep(ms: number): Promise<unknown> }
  }
  type Next = ((e: unknown) => Promise<unknown>) & { signal: AbortSignal }
  export type Register = (on: {
    (event: 'session.start', hook: ($: Engine, e: unknown, next: Next) => unknown): unknown
    (event: 'tool.run', matcher: { tool: string }, hook: ($: Engine, e: unknown, next: Next) => Promise<Answer>): unknown
  }) => unknown
}
