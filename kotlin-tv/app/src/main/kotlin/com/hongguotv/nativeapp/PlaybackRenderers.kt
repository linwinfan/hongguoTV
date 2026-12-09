// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.os.Handler
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.util.MimeTypes
import com.google.android.exoplayer2.decoder.DecoderReuseEvaluation
import com.google.android.exoplayer2.DefaultRenderersFactory
import com.google.android.exoplayer2.Renderer
import com.google.android.exoplayer2.audio.AudioSink
import com.google.android.exoplayer2.audio.DefaultAudioSink
import com.google.android.exoplayer2.audio.DefaultAudioTrackBufferSizeProvider
import com.google.android.exoplayer2.mediacodec.MediaCodecAdapter
import com.google.android.exoplayer2.mediacodec.MediaCodecInfo
import com.google.android.exoplayer2.mediacodec.MediaCodecSelector
import com.google.android.exoplayer2.video.MediaCodecVideoRenderer
import com.google.android.exoplayer2.video.VideoRendererEventListener


internal fun playbackRenderers(
    context: Context,
    diagnostics: PlaybackDiagnostics? = null,
    videoDecoderMode: () -> VideoDecoderMode,
): DefaultRenderersFactory =
    PlaybackRenderers(context, diagnostics, videoDecoderMode)
        .setEnableDecoderFallback(true)
        .setExtensionRendererMode(
            audioExtensionRendererMode(Build.VERSION.SDK_INT, BuildConfig.LEGACY_AUDIO)
        )

internal fun <T> orderVideoDecoders(
    candidates: List<T>,
    softwareOnly: (T) -> Boolean,
    hardwareAccelerated: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
    supportsCompatibleHardware: (T) -> Boolean = { false },
): List<T> {
    val (software, others) = candidates.partition(softwareOnly)
    val (supported, unsupported) = others.partition(supportsFormat)
    val preferred = supported.sortedByDescending(hardwareAccelerated)
    // Lack of a software decoder is not permission to feed an unsupported format to a driver.
    return preferred + unsupported.filter(supportsCompatibleHardware) + software
}

// Some HEVC streams declare a higher level than their coded dimensions and frame rate need.

internal fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean =
    codec.hardwareAccelerated && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        format.width > 0 && format.height > 0 && codec.isFormatFunctionallySupported(format) &&
        // 4.4: isVideoSizeAndRateSupportedV21 需 API 21，低版本不做尺寸/帧率限制（视为支持）
        (Build.VERSION.SDK_INT < 21 ||
            codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble()))


// TODO(minSdk19): ExoPlayer 2.18 无 MediaCodecVideoRenderer.Builder，原型阶段降级为 2.18 构造直连。
private class PlaybackVideoRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : MediaCodecVideoRenderer(
    context,
    codecAdapterFactory,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    // TODO(minSdk19): ExoPlayer 2.18 无 MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY 常量，取 2.18 内部默认值 30。
    MAX_DROPPED_FRAMES_TO_NOTIFY,
) {
    private var initializedMode: VideoDecoderMode? = null
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val candidates = videoDecoderCandidates(
            super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format, videoDecoderMode(),
        )
        android.util.Log.i("HGPlayback", "videoCandidates mode=${videoDecoderMode()} mime=${format.sampleMimeType} " +
            "codecs=${format.codecs} size=${format.width}x${format.height} decoders=${candidates.joinToString { it.name }}")
        return candidates
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val mode = videoDecoderMode()
        val canUseDecoder = supportsSoftwareFormat(codecInfo, newFormat) ||
            (mode != VideoDecoderMode.SOFTWARE_ONLY && (codecInfo.isFormatSupported(newFormat) ||
                supportsCompatibleHevc(codecInfo, newFormat, mode)))
        if (!canUseDecoder || initializedMode != null && initializedMode != mode) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        }
        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
    }

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        initializedMode = videoDecoderMode()
        diagnostics?.videoDecoder = configuration.codecInfo.let {
            ActiveVideoDecoder(name, it.hardwareAccelerated, it.softwareOnly)
        }
    }

    override fun onCodecReleased(name: String) {
        initializedMode = null
        diagnostics?.videoDecoder = null
        super.onCodecReleased(name)
    }

    companion object {
        private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 30
    }
}


internal fun audioExtensionRendererMode(sdk: Int, legacyAudio: Boolean): Int =
    if (legacyAudio && sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF


private class PlaybackRenderers(
    context: Context,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        // Media3 uses this selector for both track capabilities and codec initialization.
        val videoSelector = MediaCodecSelector { mimeType, secure, tunneling ->
            val candidates = mediaCodecSelector.getDecoderInfos(mimeType, secure, tunneling)
            if (videoDecoderMode() == VideoDecoderMode.SOFTWARE_ONLY) candidates.filter { it.softwareOnly } else candidates
        }
        // The only bundled extension is the Android 5 audio renderer.
        // TODO(minSdk19): ExoPlayer 2.18 无 MediaCodecVideoRenderer.Builder，也无
        //  experimentalSetLateThresholdToDropDecoderInputUs（视频落后音频时提前丢弃可弃帧的
        //  优化在原型阶段降级为默认行为），改走 2.18 构造直连。
        out += PlaybackVideoRenderer(
            context,
            getCodecAdapterFactory(),
            videoSelector,
            allowedVideoJoiningTimeMs,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            diagnostics,
            videoDecoderMode,
        )
    }

    /** Keep PCM available to AudioFlinger through brief playback-thread stalls on Android 5. */
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
        enableOffload: Boolean,
    ): AudioSink? {
        if (Build.VERSION.SDK_INT > 22) {
            return super.buildAudioSink(
                context,
                enableFloatOutput,
                enableAudioTrackPlaybackParams,
                enableOffload,
            )
        }
        // TODO(minSdk19): ExoPlayer 2.18 的 DefaultAudioSink.Builder 为无参构造（不接 Context），
        //  原型阶段按 2.18 签名调整。
        return DefaultAudioSink.Builder()
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioTrackBufferSizeProvider(
                DefaultAudioTrackBufferSizeProvider.Builder().setMinPcmBufferDurationUs(650_000).build()
            )
            .build()
    }
}
