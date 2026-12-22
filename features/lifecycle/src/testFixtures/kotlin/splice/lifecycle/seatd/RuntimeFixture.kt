package splice.lifecycle.seatd

import java.nio.file.Files
import java.nio.file.Path

/** A complete external seatd installation for tests that only check presence. Never borrow the host's binaries. */
public object RuntimeFixture {
    public fun install(home: Path) {
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        for (name in listOf("seatd", "seatd-pipe")) {
            val program = Files.writeString(bin.resolve(name), "#!/bin/sh\nexit 1\n")
            check(program.toFile().setExecutable(true))
        }
    }
}
