# Deleted tests: features-configuration (3)

### features/configuration/src/test/kotlin/splice/configuration/topology/RefusedWriteRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable instruction file is refused without a restart | **duplicate**: Refusal and unchanged bytes are checked there; restart_required false comes from one shared Written guard. | InstructionWriteCheckTest > a missing instruction file is refused and says it does not exist; TopologyRoutesTest > refusals answer findings and leave the file byte-identical |
| a topology that does not decode is refused without a restart | **duplicate**: Same decode refusal, byte-identical file, and the shared restart_required guard. | TopologyRoutesTest > refusals answer findings and leave the file byte-identical |
| a write that moves a boot-only key still says a restart is required | **duplicate**: Also writes a moved port and asserts restart_required true. | TopologyRoutesTest > a write with the mask kept lands the stored secret |
