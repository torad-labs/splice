# Deleted tests: features-modes (1)

### features/modes/src/test/kotlin/splice/modeshost/ModeServerRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a mode that throws is answered for, naming the exception and nothing it held | **duplicate**: Asserts the exact 'mode harbor failed: X' text for a generic throw; the same exact-text check on NoSuchMethodError and NotImplementedError in the covered test fails for the same leak of the thrown message. | ModeServerRoutesTest > a mode built against another API, or left unwritten, is answered for and serves the next request |
