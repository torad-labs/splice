# Deleted tests: modes-visual (2)

### modes/visual/src/test/kotlin/splice/modes/visual/VisualModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a kept page is still there for a restarted daemon | **duplicate**: The daemon-level test reads a kept page back from disk after a restart. | VisualModeServedTest > a page html_render kept is read back by its id from disk, after a restart too |
| a feed no one wrote is answered plainly as not found, never as an error | **duplicate**: The not-found answer is a 200 with found false, which the feeds route test already asserts byte for byte against the tool's text. | VisualModeTest.kt > the feeds route gives the bytes the tool reads, and found false the way the tool does for a feed not there |
