// Owner-only records shared by desktop, its launcher and local state. The port belongs to :core;
// the filesystem form lives in :integrations-storage.
package splice.core.storage

/** One change to a record. */
public fun interface RecordChange<T> {
    public operator fun invoke(record: T): T
}

/** A record read by [get] and changed by [update]. */
public interface StateRecords<T> {
    public fun get(): T

    /** [change] made to the record, written, then kept. Throws IOException with nothing changed. */
    public fun update(change: RecordChange<T>): T
}
