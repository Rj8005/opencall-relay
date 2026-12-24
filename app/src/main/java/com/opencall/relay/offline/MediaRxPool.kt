package com.opencall.relay.offline

import android.util.Log
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * A22: receive-side work (media decrypt, decoder feed) runs here instead of on the socket reader thread that also dispatches
 * control frames (chat, SOS, acks, roster). Before, one slow decoder call on a link's reader delayed every chat/SOS frame queued
 * behind it on the same socket.
 *
 * Workers: index 0 = AUDIO for every sender (audio is small and latency critical, never behind video); 1..[videoWorkers] = VIDEO
 * and codec config, picked by sender so one sender's CONFIG and FRAME stay in order. Each worker has a bounded queue; when it is
 * full the OLDEST droppable (video) item is discarded, and a new video item is dropped if nothing older is droppable. Audio and
 * config items are never discarded for video.
 */
class MediaRxPool(private val name: String = "MeshMediaRx", private val videoWorkers: Int = 3, private val capacity: Int = 48) {
    enum class Kind { AUDIO, VIDEO, CONFIG }

    private class Item(val kind: Kind, val run: Runnable)

    private class Worker(val deque: LinkedBlockingDeque<Item>, val thread: Thread)

    private val workers = ArrayList<Worker>()
    @Volatile private var closed = false
    private val dropped = AtomicLong(0)
    val droppedVideoCount: Long get() = dropped.get()

    fun workerIndexFor(kind: Kind, srcId: Long): Int =
        if (kind == Kind.AUDIO) 0 else 1 + Math.floorMod(srcId xor (srcId ushr 32), videoWorkers.toLong()).toInt()

    @Synchronized private fun worker(index: Int): Worker {
        while (workers.size <= index) {
            val i = workers.size
            val dq = LinkedBlockingDeque<Item>(capacity)
            val t = Thread({
                try {
                    while (!closed) {
                        val item = dq.take()
                        try { item.run.run() } catch (e: Throwable) { Log.e("OFFTRACE", "RXPOOL: task failed ${e.javaClass.name}: ${e.message}") }
                    }
                } catch (_: InterruptedException) { }
            }, "$name-$i").also { it.isDaemon = true }
            workers.add(Worker(dq, t))
            t.start()
        }
        return workers[index]
    }

    /** Never blocks the caller. Returns false if the task was discarded (closed, or a video item with nothing older to drop). */
    fun submit(kind: Kind, srcId: Long, task: Runnable): Boolean {
        if (closed) return false
        val w = worker(workerIndexFor(kind, srcId))
        val item = Item(kind, task)
        while (!w.deque.offerLast(item)) {
            // full: discard the oldest video item, else (new item is video) drop it, else evict the oldest of anything
            val it = w.deque.iterator()
            var removed = false
            while (it.hasNext()) { if (it.next().kind == Kind.VIDEO) { it.remove(); removed = true; dropped.incrementAndGet(); break } }
            if (!removed) {
                if (kind == Kind.VIDEO) { dropped.incrementAndGet(); return false }
                w.deque.pollFirst()
            }
        }
        return true
    }

    fun queued(): Int = synchronized(this) { workers.sumOf { it.deque.size } }

    fun close() {
        closed = true
        synchronized(this) { workers.forEach { it.deque.clear(); it.thread.interrupt() }; workers.clear() }
    }

    /** A transport instance can be started again after stop(): workers are created lazily, so this just re-allows submits. */
    fun open() { closed = false }
}
