package com.opencall.relay.online

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

/** A8.1: hold-to-record voice note as Opus at 8 kbps in Ogg (thin-pipe mode). Max 30 s. Blocking [record] — call on a worker thread. */
class OpusVoiceRecorder {
    class Result(val ogg: ByteArray, val durationMs: Int)

    private val stop = AtomicBoolean(false)
    fun requestStop() { stop.set(true) }

    @SuppressLint("MissingPermission")
    fun record(maxMs: Int = 30_000): Result? {
        val rate = OggOpus.SAMPLE_RATE
        val frameBytes = rate / 1000 * 20 * 2
        var rec: AudioRecord? = null
        var enc: MediaCodec? = null
        val packets = ArrayList<ByteArray>()
        try {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frameBytes * 4))
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, ThinPipe.THIN_OPUS_BITRATE)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also { it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start() }
            rec.startRecording()
            val pcm = ByteArray(frameBytes)
            val info = MediaCodec.BufferInfo()
            val t0 = System.currentTimeMillis()
            while (!stop.get() && System.currentTimeMillis() - t0 < maxMs) {
                var read = 0
                while (read < frameBytes && !stop.get()) { val n = rec.read(pcm, read, frameBytes - read); if (n <= 0) break; read += n }
                if (read < frameBytes) break
                val i = enc.dequeueInputBuffer(5_000)
                if (i >= 0) { val b = enc.getInputBuffer(i)!!; b.clear(); b.put(pcm); enc.queueInputBuffer(i, 0, frameBytes, System.nanoTime() / 1000, 0) }
                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        packets.add(ByteArray(info.size).also { enc.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size); get(it) } })
                    }
                    enc.releaseOutputBuffer(o, false)
                }
            }
            if (packets.size < 20) return null                               // under 0.4 s
            return Result(OggOpus.mux(packets), packets.size * 20)
        } catch (_: Exception) {
            return null
        } finally {
            try { rec?.stop(); rec?.release() } catch (_: Exception) {}
            try { enc?.stop(); enc?.release() } catch (_: Exception) {}
        }
    }
}
