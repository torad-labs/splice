# Deleted tests: tools-screen-review (2)

### tools/screen-review/browser.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| mocks render at native scale across viewer sizes | **duplicate**: Measured redundant; the restore step there already asserts the mock transform scale is 1 and the mock width matches the canvas. | browser.test.ts > a below-fold pin reloads at its full-page position and a verdict persists |

### tools/screen-review/server.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| adding a numbered folder discovers a screen without code changes | **duplicate**: It only checks that a new numbered folder appears in discover(); the incomplete-folders test already asserts a new folder's ready flag at the same list position, and the id order is asserted again in the symlink test. | server.test.ts > screen review > incomplete folders do not hide ready screens and become ready after their files land |
