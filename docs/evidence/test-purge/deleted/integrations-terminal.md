# Deleted tests: integrations-terminal (7)

### integrations/terminal/src/test/kotlin/splice/terminal/MultiSelectPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Enter honours the initial selection | **duplicate**: The Space test's off case starts from initial {a} and expects Chosen(empty), so it already fails if Enter ignores the initial selection. | MultiSelectPromptTest.kt > Space toggles a row on and off |
| non-TTY returns the initial set and emits no escape codes | **duplicate**: Parity test's checkMulti runs MultiSelectPrompt with no console, initial {a}, and asserts Chosen([a]) with empty output, which is this test's claim. | NonTtyParityTest.kt > every prompt widget is silent and defaulting when there is no console |

### integrations/terminal/src/test/kotlin/splice/terminal/TerminalModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| non-TTY runs the block with zero stty calls | **duplicate**: Parity test's checkSeam runs TerminalMode.raw with no console and its assertRawZero requires zero stty calls, the same claim as this test. | NonTtyParityTest.kt > every prompt widget is silent and defaulting when there is no console |

### integrations/terminal/src/test/kotlin/splice/terminal/WizardFrameTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| intro is a cyan-on-black padded badge | **restates-source**: Asserts the exact BG_CYAN, BLACK, space, title, RESET string, which copies WizardFrame.intro's one line, so it only turns red when that line is edited on purpose. |  |
| outro is one green line | **restates-source**: Compares outro output to GREEN + message + RESET, a copy of WizardFrame.outro's single append line, so it only fails on a deliberate style edit. |  |
| outroWarn is one yellow line | **restates-source**: Compares outroWarn output to YELLOW + message + RESET, copying WizardFrame.outroWarn's single append line, so only a deliberate colour edit fails it. |  |
| confirm with no ask argument returns the TTY-less AdminSupport default | **duplicate**: WizardFrame.confirm only delegates to ConsoleConfirm's no-console default, which the parity test's checkConfirm already asserts for true and false. | NonTtyParityTest.kt > every prompt widget is silent and defaulting when there is no console |
