import { dirname } from "node:path";

const HOST_ENV_ALLOWLIST = [
  "TERM",
  "LANG",
  "LC_ALL",
  "LC_CTYPE",
  "USER",
  "LOGNAME",
  "TMPDIR",
  "TZ",
  "SHELL",
  "SSL_CERT_FILE",
  "SSL_CERT_DIR",
] as const;

/** Host conventions only. Credentials, proxies, service buses, JVM flags, state and listener
 * selectors (including CONTROL_PROXY_PORT) must come from the fixture, never the operator. */
export function sanitizedHostEnv(
  caller: Record<string, string | undefined> = process.env,
): Record<string, string> {
  const clean: Record<string, string> = {};
  for (const key of HOST_ENV_ALLOWLIST) {
    const val = caller[key];
    if (val) clean[key] = val;
  }
  return clean;
}

/** Private Java fixtures with a standalone config keep their home beside that config. Without
 * HOME, the JVM would still use the operator's passwd entry even after dropping the environment. */
export function daemonEnv(
  own: Record<string, string>,
  caller: Record<string, string | undefined> = process.env,
): Record<string, string> {
  return {
    ...sanitizedHostEnv(caller),
    PATH: caller.PATH || "/usr/bin:/bin",
    ...(own.SPLICE_CONFIG ? { HOME: dirname(own.SPLICE_CONFIG) } : {}),
    ...own,
  };
}
