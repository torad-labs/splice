package splice.codemode

// why: twice the operator's observed ten-session peak needs five four-engine hosts, plus recovery headroom.
public const val DEFAULT_MAX_WORKERS: Int = 6

// why: each host's protocol JVM has 512 MiB, independent of its sessions' native guest heaps.
public const val DEFAULT_HEAP_MB: Int = 512

// why: twice the observed ten-session peak fits below a 44 GiB memory throttle point on the process's slice.
// Six hosts at 1152 MiB plus 21 engines at 832 MiB reserve 24384 MiB; the 22nd needs 25216 MiB.
public const val DEFAULT_POOL_MEMORY_MB: Long = 24L * 1024

/** Starts a host at the OS boundary; injectable for ownership and boot measurements. */
public fun interface WorkerSpawn {
    public operator fun invoke(builder: ProcessBuilder): Process
}
