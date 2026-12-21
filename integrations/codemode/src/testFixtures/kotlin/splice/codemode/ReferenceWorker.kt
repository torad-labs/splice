package splice.codemode

/** Pin and verify the reference archive, even if an installation swaps its pathname during a test. */
internal val referenceWorker = WorkerArchive(
    "splice/codemode/CodeModeWorker.class",
    ReferenceArchiveStamp.entries(),
    ReferenceArchiveStamp.fingerprint(),
)
