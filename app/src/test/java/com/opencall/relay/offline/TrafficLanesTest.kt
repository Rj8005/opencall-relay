package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TrafficLanesTest {
    private val T_CONFIG: Byte = 1; private val T_FRAME: Byte = 2; private val T_AUDIO: Byte = 3; private val T_CHAT: Byte = 4
    private val T_SOS: Byte = 20; private val T_FRAME_TS: Byte = 37; private val T_AUDIO_TS: Byte = 38; private val T_CONFIG_LOW: Byte = 39
    private val T_FRAME_LOW: Byte = 40; private val T_CHAT_MSG: Byte = 51; private val T_PTT_AUDIO: Byte = 49

    @Test fun `every video type is VIDEO, every audio type is AUDIO, the rest is CONTROL`() {
        listOf(T_FRAME, T_FRAME_TS, T_FRAME_LOW).forEach { assertEquals("type $it", PeerLink.Lane.VIDEO, PeerLink.laneOfType(it)) }
        listOf(T_AUDIO, T_AUDIO_TS, T_PTT_AUDIO).forEach { assertEquals("type $it", PeerLink.Lane.AUDIO, PeerLink.laneOfType(it)) }
        listOf(T_CONFIG, T_CONFIG_LOW, T_CHAT, T_SOS, T_CHAT_MSG, 52, 24, 48, 11).forEach {
            assertEquals("type $it", PeerLink.Lane.CONTROL, PeerLink.laneOfType(it.toByte()))
        }
    }

    /** A socket that drains at [bytesPerSec] and records when each frame's LAST byte went out (keyed by frame type). */
    private class SlowSink(val bytesPerSec: Long) : OutputStream() {
        val done = java.util.concurrent.ConcurrentHashMap<Byte, Long>()
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {
            Thread.sleep(len * 1000L / bytesPerSec)
            if (len > 18) done.putIfAbsent(b[18], System.nanoTime())
        }
    }

    @Test fun `chat and SOS stay under 200 ms while a 3 Mbps video flood saturates the socket`() {
        val sink = SlowSink(bytesPerSec = 3_000_000L / 8)                       // 3 Mbps drain
        val link = PeerLink(7L, "peer", DataOutputStream(sink), DataInputStream(ByteArrayInputStream(ByteArray(0))))
        link.startWriter()
        val nal = byteArrayOf(0, 0, 0, 1, 0x61)
        // offered load is ~2x the link: a 7 KB timestamped video frame every 8 ms (~7 Mbps)
        val flood = Thread {
            repeat(60) {
                link.enqueue(MeshFrame.encode(1L, 2L, 8, T_FRAME_TS, nal + ByteArray(7_000)))
                Thread.sleep(8)
            }
        }
        flood.start()
        Thread.sleep(150)                                                        // let the video queue fill and stay full
        val t0 = System.nanoTime()
        link.enqueue(MeshFrame.encode(1L, 2L, 8, T_CHAT_MSG, ByteArray(40)))
        link.enqueue(MeshFrame.encode(1L, 2L, 8, T_SOS, ByteArray(60)))
        val deadline = System.currentTimeMillis() + 2_000
        while ((sink.done[T_CHAT_MSG] == null || sink.done[T_SOS] == null) && System.currentTimeMillis() < deadline) Thread.sleep(2)
        flood.join(); link.close()
        val chatMs = (sink.done[T_CHAT_MSG]!! - t0) / 1_000_000; val sosMs = (sink.done[T_SOS]!! - t0) / 1_000_000
        assertTrue("chat took ${chatMs}ms", chatMs < 200)
        assertTrue("SOS took ${sosMs}ms", sosMs < 200)
    }

    @Test fun `lane stats report depth and oldest age`() {
        val link = PeerLink(7L, "p", DataOutputStream(java.io.ByteArrayOutputStream()), DataInputStream(ByteArrayInputStream(ByteArray(0))))
        link.enqueue(MeshFrame.encode(1L, 2L, 8, T_CHAT, ByteArray(4)))
        link.enqueue(MeshFrame.encode(1L, 2L, 8, T_FRAME_TS, ByteArray(40)))
        val s = link.laneStats(System.nanoTime() + 50_000_000L)
        assertTrue(s, s.startsWith("ctl=1/")); assertTrue(s, s.contains("vid=1/")); assertTrue(s, s.contains("aud=0/0ms"))
    }

    @Test fun `media rx never blocks the caller and a stuck video worker does not stall audio`() {
        val pool = MediaRxPool(videoWorkers = 1, capacity = 4)
        val release = CountDownLatch(1); val audioRan = CountDownLatch(1)
        assertTrue(pool.submit(MediaRxPool.Kind.VIDEO, 1L) { release.await() })           // wedges the video worker
        assertTrue(pool.submit(MediaRxPool.Kind.AUDIO, 1L) { audioRan.countDown() })
        assertTrue("audio must run while video is wedged", audioRan.await(1, TimeUnit.SECONDS))
        release.countDown(); pool.close()
    }

    @Test fun `media rx drops the oldest video when full but keeps config and audio`() {
        val pool = MediaRxPool(videoWorkers = 1, capacity = 3)
        val block = CountDownLatch(1); val ran = java.util.Collections.synchronizedList(ArrayList<String>())
        pool.submit(MediaRxPool.Kind.VIDEO, 1L) { block.await() }
        Thread.sleep(50)                                                                   // worker now holds the blocker, queue empty
        pool.submit(MediaRxPool.Kind.CONFIG, 1L) { ran.add("config") }
        pool.submit(MediaRxPool.Kind.VIDEO, 1L) { ran.add("v1") }
        pool.submit(MediaRxPool.Kind.VIDEO, 1L) { ran.add("v2") }
        pool.submit(MediaRxPool.Kind.VIDEO, 1L) { ran.add("v3") }                          // full: v1 (oldest video) is discarded
        assertEquals(1, pool.droppedVideoCount.toInt())
        block.countDown(); Thread.sleep(200); pool.close()
        assertEquals(listOf("config", "v2", "v3"), ran.toList())                           // order kept per sender, config survived
    }

    @Test fun `one sender's frames keep their order`() {
        val pool = MediaRxPool(videoWorkers = 3, capacity = 100)
        val seen = java.util.Collections.synchronizedList(ArrayList<Int>()); val done = CountDownLatch(50)
        (1..50).forEach { i -> pool.submit(MediaRxPool.Kind.VIDEO, 42L) { seen.add(i); done.countDown() } }
        assertTrue(done.await(2, TimeUnit.SECONDS)); pool.close()
        assertEquals((1..50).toList(), seen.toList())
    }
}
