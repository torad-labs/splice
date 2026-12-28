# Deleted tests: tools-console (5)

### tools/console/accounts-sign-in.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Add requests a new slot rather than signing the primary back in | **duplicate**: It asserts only that Add posts intent add, which the openai Add test in accounts-other-providers.test.ts already asserts through the same generic path; the file's MEASURED-REDUNDANT flag confirms no unique branch. | accounts-other-providers.test.ts > the Add flow posts intent add to the openai login route |

### tools/console/deck-raw.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| tokens, a page's own new token and a custom property set from a figure pass | **duplicate**: It only checks that the checker passes legitimate tokens and a custom property, which the real-pages run already asserts clean; the marked-redundant measurement confirms it is not the only test on any branch. | deck-raw.test.ts > every page's own stylesheet and script in the console holds no raw value |

### tools/console/live.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a computed style read on a page that redraws in bursts is the drawn element's style on every read | **duplicate**: It runs the same live() helper against the same burst fixture as the box-read test, only with getComputedStyle instead of a box, so the same mistake fails both and the box test is kept. | live.test.ts > a box read on a page that redraws in bursts is the drawn element's box on every read |

### tools/console/pages-load.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the console folder holds the eight Night Deck pages and no other | **restates-source**: It compares the folder listing with a hard-coded list of eight filenames that is repeated in pages-rest and pages-size, so it goes red only when someone edits that literal on purpose. |  |

### tools/console/providers-sign-in-opens.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| Providers: Sign in opens the provider's page by itself, with no second press | **duplicate**: The sign-in flow test presses Sign in and asserts the tab reaches the provider's authorize page. | signin-says.test.ts > Providers glass: a sign-in that lands says Signed in as &lt;label> without a reload |
