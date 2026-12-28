# Deleted tests: features-mods (1)

### features/mods/src/test/kotlin/splice/mods/install/ModBunTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| standalone bun on PATH wins over seatd-pipe and sets no BUN_BE_BUN env | **duplicate**: Standalone PATH bun resolution with an empty runtime env is already asserted by the covered test; the child-env check adds nothing since childEnv derives from runtime.env. | ModBunTest > newly available standalone bun takes priority over a recorded seatd-pipe fallback |
