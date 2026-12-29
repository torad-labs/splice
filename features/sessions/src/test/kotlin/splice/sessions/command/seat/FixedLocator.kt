package splice.sessions.command.seat

import java.nio.file.Path

/** Finds seatd at [path], or nowhere when it is null. */
internal fun fixedLocator(path: Path?): SeatdLocator = object : SeatdLocator {
    override fun find(): Path? = path
}
