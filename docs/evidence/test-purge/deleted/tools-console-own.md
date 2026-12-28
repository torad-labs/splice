# Deleted tests: tools-console-own (1)

### tools/console-own/home.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a home outside the temp folder is refused | **duplicate**: A home outside the temp folder hits the same 'is outside /tmp' refusal line as the later test, which asserts that message more strictly. | home.test.ts > a home under the per-user temp folder is refused, and a refused home leaves no folder behind |
