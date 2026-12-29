// The L3 wall's fixture, shared by the suites that enter the wall: the write-time hook, the git hooks and a real push.
// VIOLATION holds `message_stop` outside the sole emitter (kt-l3-sole-wire-terminals, error severity). CLEAN is clean under
// every wall, and only the body differs. TARGET is in the rule's scope and is not the emitter.
export const TARGET = "core/src/main/kotlin/splice/core/Probe.kt";
export const VIOLATION = 'class Probe {\n    fun endTurn(out: Writer) {\n        out.write("message_stop")\n    }\n}\n';
export const CLEAN = "class Probe {\n    fun endTurn(out: Writer) {\n        out.close()\n    }\n}\n";
