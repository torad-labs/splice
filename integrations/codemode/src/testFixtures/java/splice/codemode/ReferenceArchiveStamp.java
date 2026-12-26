package splice.codemode;

/** Loaded through the JVM's class loader, not a resource URL that can reopen a replaced pathname. */
final class ReferenceArchiveStamp {
    private ReferenceArchiveStamp() {}

    static String fingerprint() {
        return ReferenceArchiveFingerprint.VALUE;
    }

    static String[] entries() {
        return ReferenceArchiveFingerprint.ENTRIES.clone();
    }
}
