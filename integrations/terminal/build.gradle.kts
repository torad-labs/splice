plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    // api: ChoicePrompt writes through core's TerminalOutput, which its callers hand it.
    api(project(":core"))
}
