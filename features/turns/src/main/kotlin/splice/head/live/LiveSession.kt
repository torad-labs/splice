// NEW 2026-11-19 (reply-stream): one session as its followers see it: who follows it and which of its turns are in
// flight. Every change happens under this object's lock, the one a turn appends its frames under, so a follower that
// joins takes its snapshot and is registered with no frame falling between the two or landing in both.
package splice.head.live

/** What the hub does with a session nobody follows and no turn is in flight on: forgets it. */
internal fun interface SessionForget {
    fun forget(session: LiveSession)
}

/** One session's followers and its turns in flight, in the order they started. Every member that changes them runs
 *  under this object's lock: [written], [cut] and [leave] take it themselves, and the hub holds it around the rest. */
internal class LiveSession(val id: String, private val forget: SessionForget) {
    /** Set once the hub has forgotten this session; a hub that finds it set makes a fresh one. */
    var retired: Boolean = false
        private set

    private val followers = ArrayList<LiveFollower>()
    private val turns = LinkedHashMap<String, LiveReply>()

    /** The last suggestion of what the person might say next, whole: it stands until the session's next reply starts, and
     *  Claude Code writes it nowhere, so a follower that joins later gets it from here. */
    private var suggestion: List<String> = emptyList()

    /** A follower joins: its queue begins with the snapshot of each turn in flight, in the order the turns started,
     *  and it gets every event from here on. A turn whose frames already hold its end is no longer in flight. Under
     *  the lock (the hub's). */
    fun join(overflow: FollowerOverflow): LiveFollow {
        val snapshot = ArrayList<String>()
        val ended = ArrayList<LiveReply>()
        for (reply in turns.values) {
            val events = reply.snapshot()
            if (events != null) {
                snapshot += events
            } else {
                ended += reply
                keep(reply)
            }
        }
        val follower = LiveFollower(suggestion + snapshot, overflow)
        followers += follower
        // Only once the follower is registered: the last turn to finish retires a session nobody follows.
        ended.forEach(::finish)
        return LiveFollow(LiveWire.hello(id, turns.keys.toList()), follower, this)
    }

    fun leave(follower: LiveFollower): Unit = synchronized(this) {
        followers.remove(follower)
        retireIfIdle()
    }

    /** [reply]'s response began reaching its client. Under the lock (the hub's). */
    fun started(reply: LiveReply) {
        turns[reply.id] = reply
        if (reply.facts.agent == null) suggestion = emptyList()
        if (followers.isNotEmpty()) publish(listOf(reply.opening()))
    }

    /** [frame] was written toward [reply]'s client. With nobody following, it is only held for a later joiner. */
    fun written(reply: LiveReply, frame: String): Unit = synchronized(this) {
        if (turns[reply.id] !== reply) return
        reply.hold(frame)
        if (followers.isEmpty()) return
        publish(reply.follow(frame))
        if (reply.ended) finish(reply)
    }

    /** [reply] ended without its client being sent a stop or an error: its followers get its `end` as cut. */
    fun cut(reply: LiveReply): Unit = synchronized(this) {
        if (turns[reply.id] !== reply) return
        if (followers.isNotEmpty()) publish(listOf(reply.cutEnding()))
        finish(reply)
    }

    /** A non-stream turn's whole answer, for whoever follows now; it is never in flight. Under the lock (the hub's). */
    fun answered(reply: LiveReply, answer: LiveAnswer) {
        if (followers.isNotEmpty()) publish(reply.answered(answer))
    }

    /** Forgotten by the hub once nobody follows and nothing is in flight. Under the lock. */
    fun retireIfIdle() {
        val inUse = followers.isNotEmpty() || turns.isNotEmpty() || suggestion.isNotEmpty()
        if (retired || inUse) return
        retired = true
        forget.forget(this)
    }

    /** An ended suggestion, kept whole while its frames are still held. */
    private fun keep(reply: LiveReply) {
        if (reply.facts.suggestion) suggestion = reply.whole().orEmpty()
    }

    private fun finish(reply: LiveReply) {
        turns.remove(reply.id)
        keep(reply)
        reply.release()
        retireIfIdle()
    }

    /** Every follower gets [events], in order. One whose queue is full is dropped: its response ends, and it can
     *  connect again for the snapshot. */
    private fun publish(events: List<String>) {
        if (events.isEmpty()) return
        val behind = followers.filterNot { follower -> events.all(follower::offer) }
        if (behind.isEmpty()) return
        // Forgotten first, then told: ending a follower's writer may run its cleanup on this very thread.
        followers.removeAll(behind.toSet())
        behind.forEach(LiveFollower::drop)
    }
}
