/** The UTF-8 locale the gate gives every child it starts.
 *
 * A caller's LANG/LC_ALL reaches the remote shell over ssh (SendEnv LANG LC_*), the Gradle daemon and every
 * test JVM, where Java derives its native encoding from it: under POSIX, non-ASCII paths throw
 * InvalidPathException and glyphs print as `?`, reddening suites unrelated to the tree being judged.
 * Linux CI runners and the build boxes use C.UTF-8; macOS has no C.UTF-8 locale, so it gets en_US.UTF-8. */
export function utf8Env(platform: string = process.platform): { LC_ALL: string; LANG: string } {
  const locale = platform === "darwin" ? "en_US.UTF-8" : "C.UTF-8";
  return { LC_ALL: locale, LANG: locale };
}
