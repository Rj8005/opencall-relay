package com.opencall.relay.offline

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/** A6.5: 16 kHz mono 16-bit PCM -> AAC-LC in an MP4 container (audio/mp4) — the same format voice notes already use, so a
 *  missed PTT turn is stored as an ordinary voice note. Blocking; call off the main thread. Null on any codec failure. */
object PcmToM4a {
    fun encode(pcm: ByteArray, cacheDir: File, sampleRate: Int = 16000): ByteArray? {
        val out = File(cacheDir, "ptt_missed_${System.nanoTime()}.m4a")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        return try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start() }
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1; var offset = 0; var inputDone = false; var outputDone = false
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + 15_000
            while (!outputDone && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val b = codec.getInputBuffer(i)!!; b.clear()
                        val n = minOf(b.remaining(), pcm.size - offset)
                        if (n <= 0) { codec.queueInputBuffer(i, 0, 0, offset.toLong() * 1_000_000L / (sampleRate * 2), MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { b.put(pcm, offset, n); codec.queueInputBuffer(i, 0, n, offset.toLong() * 1_000_000L / (sampleRate * 2), 0); offset += n }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> track = muxer.addTrack(codec.outputFormat).also { muxer.start() }
                    o >= 0 -> {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) muxer.writeSampleData(track, codec.getOutputBuffer(o)!!, info)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        codec.releaseOutputBuffer(o, false)
                    }
                }
            }
            if (track < 0) null else { muxer.stop(); out.readBytes() }
        } catch (_: Exception) { null } finally {
            try { codec?.stop(); codec?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            out.delete()
        }
    }
}
