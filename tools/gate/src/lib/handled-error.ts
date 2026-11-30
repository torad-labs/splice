/**
 * Structured error handling for Splice TypeScript tooling.
 *
 * Replaces bare/swallowed `catch {}` blocks with explicit errno checks or genuine structured
 * recording in an observable bounded ring buffer (and optional stderr reporting).
 */

export interface HandledErrorRecord {
  readonly operation: string;
  readonly message: string;
  readonly code?: string;
  readonly timestampMs: number;
}

export interface RecordErrorOptions {
  /** Write a structured diagnostic line to stderr in addition to recording. */
  readonly stderr?: boolean;
}

const MAX_RECORDS = 256;
const ring: HandledErrorRecord[] = [];
let totalRecorded = 0;

/** Extracts a POSIX/Node error code (e.g. `"ENOENT"`, `"ESRCH"`) if present on `err`. */
export function errorCode(err: unknown): string | undefined {
  if (err === null || typeof err !== "object") return undefined;
  const code = (err as { readonly code?: unknown }).code;
  return typeof code === "string" ? code : undefined;
}

/** Returns true when `err` carries one of the expected POSIX/Node error codes. */
export function isErrno(err: unknown, ...codes: readonly string[]): boolean {
  const code = errorCode(err);
  return code !== undefined && codes.includes(code);
}

/** Formats an unknown caught value into a concise diagnostic string. */
export function errorMessage(err: unknown): string {
  if (err instanceof Error) return err.message || err.name;
  return String(err);
}

/**
 * Records a legitimately handled fallback/cleanup/probe error into the bounded observable ring
 * buffer and increments the global counter. Writes to `console.error` when `options.stderr` is
 * true or `SPLICE_LOG_HANDLED_ERRORS=1` is set in the environment.
 */
export function recordHandledError(
  operation: string,
  err: unknown,
  options?: RecordErrorOptions,
): HandledErrorRecord {
  const code = errorCode(err);
  const message = errorMessage(err);
  const record: HandledErrorRecord = code !== undefined
    ? { operation, message, code, timestampMs: Date.now() }
    : { operation, message, timestampMs: Date.now() };
  if (ring.length >= MAX_RECORDS) ring.shift();
  ring.push(record);
  totalRecorded += 1;
  const shouldLog = options?.stderr ?? process.env.SPLICE_LOG_HANDLED_ERRORS === "1";
  if (shouldLog) {
    const suffix = code !== undefined ? `${code}: ${message}` : message;
    console.error(`[handled-error] ${operation}: ${suffix}`);
  }
  return record;
}

/** Records a handled error and always logs it to stderr. */
export function logHandledError(operation: string, err: unknown): HandledErrorRecord {
  return recordHandledError(operation, err, { stderr: true });
}

/** Total number of handled errors recorded in this process. */
export function handledErrorCount(): number {
  return totalRecorded;
}

/** Snapshot of the most recent recorded handled errors (up to 256). */
export function recentHandledErrors(): readonly HandledErrorRecord[] {
  return [...ring];
}

/** Clears the ring buffer and counter (for unit tests). */
export function clearHandledErrorsForTest(): void {
  ring.length = 0;
  totalRecorded = 0;
}
