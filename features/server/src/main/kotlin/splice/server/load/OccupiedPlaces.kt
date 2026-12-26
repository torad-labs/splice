package splice.server.load

/** The places under the caps that one turn holds. Giving them back twice changes nothing. */
internal interface OccupiedPlaces {
    fun release()
}
