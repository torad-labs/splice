package splice.mods.testing

import splice.launch.ModsOff
import splice.mods.ModProjects
import splice.mods.install.InstalledMods
import splice.mods.run.ModEvent
import splice.mods.run.ModEventHub
import java.nio.file.Path

fun InstalledMods.installBunPath(): Path? = bun.atInstall()

fun ModProjects.observeServed(listener: (Path) -> Unit) = onServe { listener(it) }

fun ModEventHub.hasListener(name: String): Boolean = listening(name)

fun ModEventHub.enqueue(event: ModEvent, off: ModsOff? = null) = offer(event, off)
