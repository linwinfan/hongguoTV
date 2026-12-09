// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.media.AudioManager
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.analytics.AnalyticsListener
import com.google.android.exoplayer2.analytics.AnalyticsListener.EventTime
import com.google.android.exoplayer2.video.VideoFrameMetadataListener

internal fun systemMediaVolumeInfo(context: Context): String = try {
    val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    if (manager == null) "系统媒体音量 无法读取" else buildString {
        append("系统媒体音量 ${manager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
        if (Build.VERSION.SDK_INT >= 23 && manager.isStreamMute(AudioManager.STREAM_MUSIC)) append(" · 已静音")
        // 4.4: AudioManager.isVolumeFixed 为 API 21，<21 无法读取固定音量状态，跳过该项展示（视觉降级）
        if (Build.VERSION.SDK_INT >= 21 && manager.isVolumeFixed) append(" · 系统固定音量")
    }
} catch (_: RuntimeException) { "系统媒体音量 无法读取" }

internal data class ActiveVideoDecoder(val name: String, val hardwareAccelerated: Boolean, val softwareOnly: Boolean) {
    val typeLabel: String
        get() = when {
            softwareOnly -> "软解"
            hardwareAccelerated -> "硬解"
            else -> "类型未知"
        }
}

internal fun playbackVideoInfo(quality: String, format: Format?, decoder: ActiveVideoDecoder?): String = buildString {
    if (quality.isNotBlank()) appendLine("播放档位 $quality")
    if (format != null) {
        if (format.width > 0 && format.height > 0) appendLine("片源尺寸 ${format.width} × ${format.height}")
        val codec = when (format.sampleMimeType) {
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_H264 -> "H.264"
            else -> format.sampleMimeType
        }
        val codecLabel = listOfNotNull(codec, format.codecs?.takeIf(String::isNotBlank)).joinToString(" · ")
        if (codecLabel.isNotEmpty()) appendLine("视频编码 $codecLabel")
    }
    append(if (decoder == null) "解码器 尚未初始化" else "解码器 ${decoder.typeLabel} · ${decoder.name}")
}

/** Event timestamps and media positions allow correlation with the periodic decoder counters. */
internal class PlaybackDiagnostics(private val screen: String) : AnalyticsListener, VideoFrameMetadataListener {
    // The playback thread writes this sequence and the Activity samples it on the main thread.
    @Volatile var videoFrameSequence = 0L
        private set
    private var lastFramePresentationTimeUs = C.TIME_UNSET

    override fun onVideoFrameAboutToBeRendered(
        presentationTimeUs: Long,
        releaseTimeNs: Long,
        format: Format,
        mediaFormat: MediaFormat?,
    ) {
        if (presentationTimeUs == lastFramePresentationTimeUs) return
        lastFramePresentationTimeUs = presentationTimeUs
        videoFrameSequence++
    }

    @Volatile var lastAudioDecoder: String? = null
        private set
    // TODO(minSdk19): ExoPlayer 2.18 无此 API（AudioSink.AudioTrackConfig 及 AnalyticsListener 的
    //  onAudioTrackInitialized/onAudioTrackReleased 回调均不存在），原型阶段降级：不再跟踪 AudioTrack 配置。
    @Volatile var lastVideoDecoder: ActiveVideoDecoder? = null
        private set
    @Volatile var lastVideoFormat: Format? = null
        private set
    @Volatile var videoDecoder: ActiveVideoDecoder? = null
        set(value) {
            field = value
            if (value != null) lastVideoDecoder = value
        }

    private fun record(event: EventTime, message: String) {
        Log.i("HGPlayback", "$screen tMs=${event.realtimeMs} item=${event.currentWindowIndex} posMs=${event.currentPlaybackPositionMs} bufferedMs=${event.totalBufferedDurationMs} $message")
    }

    override fun onDroppedVideoFrames(eventTime: EventTime, droppedFrames: Int, elapsedMs: Long) =
        record(eventTime, "dropped=$droppedFrames intervalMs=$elapsedMs")

    override fun onAudioUnderrun(eventTime: EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) =
        record(eventTime, "audioUnderrun bufferBytes=$bufferSize audioBufferMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs")

    // TODO(minSdk19): ExoPlayer 2.18 无此 API，原型阶段降级——onAudioTrackInitialized/onAudioTrackReleased
    //  这两个 AnalyticsListener 回调在 2.18.7 不存在，相关 AudioTrack 计数与配置记录逻辑删除。

    override fun onPlaybackStateChanged(eventTime: EventTime, state: Int) =
        record(eventTime, "state=$state")

    override fun onAudioDecoderInitialized(eventTime: EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        lastAudioDecoder = decoderName
        record(eventTime, "audioDecoder=$decoderName")
    }

    fun audioInfo(format: Format?, selected: Boolean, volume: Float?): String = buildString {
        appendLine(if (selected) "音轨 已选择" else "音轨 未选择")
        format?.let { appendLine("音频格式 ${it.sampleMimeType} · ${it.sampleRate} Hz · ${it.channelCount} 声道") }
        appendLine("最近音频解码器 ${lastAudioDecoder ?: "尚未初始化"}")
        // TODO(minSdk19): ExoPlayer 2.18 无 AudioTrackConfig，音频输出（AudioTrack）配置不可得，原型阶段降级为固定文案。
        append("音频输出 未提供")
        volume?.let { append("\n播放器音量 ${(it * 100).toInt()}%") }
    }

    override fun onVideoDecoderInitialized(eventTime: EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
        record(eventTime, "videoDecoder=$decoderName initMs=$initializationDurationMs")

    override fun onVideoDecoderReleased(eventTime: EventTime, decoderName: String) =
        record(eventTime, "videoDecoderReleased=$decoderName")

    override fun onVideoInputFormatChanged(eventTime: EventTime, format: Format, decoderReuseEvaluation: com.google.android.exoplayer2.decoder.DecoderReuseEvaluation?) {
        lastVideoFormat = format
        record(eventTime, "videoFormat=${format.sampleMimeType}/${format.codecs} size=${format.width}x${format.height} " +
            "fps=${format.frameRate} reuse=${decoderReuseEvaluation?.result} discard=${decoderReuseEvaluation?.discardReasons}")
    }
}
