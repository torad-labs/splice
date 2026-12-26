package splice.codemode

import splice.core.topology.CODE_MODE_HEAP_MB
import splice.core.topology.CODE_MODE_MEMORY_MB

// why: twice the operator's observed ten-session peak needs five four-engine hosts, plus recovery headroom.
public const val DEFAULT_MAX_WORKERS: Int = 6

// why: each host's protocol JVM has 512 MiB, independent of its sessions' native guest heaps.
public const val DEFAULT_HEAP_MB: Int = CODE_MODE_HEAP_MB

// why: twice the observed ten-session peak fits below a 44 GiB memory throttle point on the process's slice.
// Six hosts at 1152 MiB plus 21 engines at 832 MiB reserve 24384 MiB; the 22nd needs 25216 MiB.
public const val DEFAULT_POOL_MEMORY_MB: Long = CODE_MODE_MEMORY_MB

/** Starts a host at the OS boundary; injectable for ownership and boot measurements. */
public fun interface WorkerSpawn {
    public operator fun invoke(builder: ProcessBuilder): Process
}
