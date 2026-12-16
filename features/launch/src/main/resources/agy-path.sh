# The companion resolves bare agy itself, including on a mid-session switch to Gemini.
# Keep the default bridge flags and never outrank a command already on PATH.
agy_path() {
  case "${HOME:-}" in /*) ;; *) return 0 ;; esac
  if [ -f "$HOME/.local/bin/agy" ] && [ -x "$HOME/.local/bin/agy" ] && ! command -v agy >/dev/null 2>&1; then
    export PATH="${PATH:+$PATH:}$HOME/.local/bin"
  fi
}
