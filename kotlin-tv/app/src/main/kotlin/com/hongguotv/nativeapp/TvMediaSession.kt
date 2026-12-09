// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 系统媒体控制适配：将播放、暂停、跳转等系统指令转交应用回调。

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Foreground-only session; no background playback service or extra runtime dependency. */
class TvMediaSession(
    context: Context,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkip: (Int) -> Unit,
    onStop: () -> Unit,
) {
    // TODO(minSdk19): android.media.session.* 为 API 21 整包，4.4 上不创建会话，TV 媒体键控制降级为不可用
    private val session: MediaSession? =
        if (Build.VERSION.SDK_INT >= 21) {
            MediaSession(context, "HongguoTV").apply {
                setCallback(
                    object : MediaSession.Callback() {
                        override fun onPlay() = onPlay.invoke()

                        override fun onPause() = onPause.invoke()

                        override fun onSeekTo(pos: Long) = onSeek(pos)

                        override fun onSkipToNext() = onSkip(1)

                        override fun onSkipToPrevious() = onSkip(-1)

                        override fun onStop() = onStop.invoke()
                    },
                    Handler(Looper.getMainLooper()),
                )
            }
        } else {
            // 4.4: 无 MediaSession，会话保持 null，各方法早退
            null
        }
    private var metadataKey = ""

    fun update(
        title: String,
        episode: Int,
        duration: Long,
        position: Long,
        speed: Float,
        state: Int,
        previous: Boolean,
        next: Boolean,
    ) {
        // TODO(minSdk19): 4.4 无 MediaSession，媒体会话更新降级为不可用
        if (Build.VERSION.SDK_INT >= 21) {
            val s = session ?: return
            val key = "$title/$episode/$duration"
            if (metadataKey != key) {
                metadataKey = key
                s.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, "第 ${episode+1} 集")
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
                        .build()
                )
            }
            var actions =
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP
            if (duration > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
            if (previous) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if (next) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, position, if (state == PlaybackState.STATE_PLAYING) speed else 0f)
                    .build()
            )
            s.isActive = true
        }
    }

    fun deactivate() {
        // TODO(minSdk19): 4.4 无 MediaSession，降级为不可用
        if (Build.VERSION.SDK_INT >= 21) {
            session?.let { it.isActive = false }
        }
    }

    fun release() {
        // TODO(minSdk19): 4.4 无 MediaSession，降级为不可用
        if (Build.VERSION.SDK_INT >= 21) {
            session?.release()
        }
    }
}
