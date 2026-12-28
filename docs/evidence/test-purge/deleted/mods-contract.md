# Deleted tests: mods-contract (6)

### mods/contract/examples.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a misspelled field | **duplicate**: A misspelled field goes through the same errors() type-check path as the status case, so a broken checker is already caught there. | examples.test.ts > a wrong field in an example is a type error > a status outside the shared set |
| a view uri that is not ui:// | **duplicate**: A non-ui:// view uri is caught by the same errors() type-check path that the status case already exercises. | examples.test.ts > a wrong field in an example is a type error > a status outside the shared set |
| a label key in upper case is caught | **cannot-fail**: It applies a regex literal to a hard-coded object key and never calls any product code, so no change to the mod contract can turn it red. |  |
| a turn's input includes what was read from and written to the cache | **tests-its-own-stand-in**: It checks arithmetic on a hand-written turn-complete.json fixture that no runtime code reads, so it guards only the fixture against itself. |  |
| mod.start names itself among what is served, and each refusal begins with the mod's name | **duplicate**: It checks the same served-list and mod-name refusal prefix on the example fixture that the host test checks from the live mod.start event. | host.test.ts > mod.start sees the same served handlers and refusals as the daemon |
| every tool it declares has its schema and description beside the manifest | **duplicate**: It only checks that each declared tool file is non-empty, which the packaged host load of the example already fails on if missing. | host.test.ts > the packaged host serves the reviews example from a labelled session to a refreshed queue |
