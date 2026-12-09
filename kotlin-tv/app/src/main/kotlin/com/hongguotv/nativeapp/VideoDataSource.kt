// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 视频数据源适配：连接播放器读取请求与底层视频数据处理。

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.BaseDataSource
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.hongguotv.core.PlaybackDiagnosticException
import com.hongguotv.core.RemoteVideo
import java.io.IOException

/** Identify disposable samples so the video renderer can catch up before decoding them. */
internal fun playbackSourceFactory(dataSource: DataSource.Factory) =
    ProgressiveMediaSource.Factory(
        dataSource,
        // TODO(minSdk19): ExoPlayer 2.18 无此 API（Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES
        //  / _H265 常量不存在），无法设置对应 Mp4Extractor flags，原型阶段降级为默认 ExtractorsFactory
        DefaultExtractorsFactory(),
    )


class VideoDataSource(private val video: RemoteVideo) : BaseDataSource(true) {
    private var position = 0L
    private var remaining = 0L
    private var reader: java.io.InputStream? = null
    private var rangeRemaining = 0
    private var opened = false
    private var uri: Uri? = null

    override fun open(spec: DataSpec): Long {
        reader?.close()
        reader = null
        rangeRemaining = 0
        transferInitializing(spec)
        uri = spec.uri
        position = spec.position
        if (position > video.total) throw java.io.IOException("读取位置超出视频长度")
        remaining =
            if (spec.length == C.LENGTH_UNSET.toLong()) video.total - position
            else minOf(spec.length, video.total - position)
        opened = true
        transferStarted(spec)
        return remaining
    }

    override fun read(target: ByteArray, targetOffset: Int, length: Int): Int = try {
        readSegment(target, targetOffset, length)
    } catch (error: IOException) {
        error.addSuppressed(PlaybackDiagnosticException("stage=media-range"))
        throw error
    }

    private fun readSegment(target: ByteArray, targetOffset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val cached = if (reader == null) video.cachedBytes(position) else 0
        val count =
            if (cached > 0) {
                val bytes =
                    video.read(
                        position,
                        minOf(length.toLong(), cached.toLong(), remaining, 32 * 1024L).toInt(),
                    )
                bytes.copyInto(target, targetOffset)
                bytes.size
            } else {
                if (reader == null) {
                    rangeRemaining = minOf(512 * 1024L, remaining).toInt()
                    reader = video.openRead(position, rangeRemaining)
                }
                val n =
                    reader!!.read(
                        target,
                        targetOffset,
                        minOf(length.toLong(), remaining, rangeRemaining.toLong()).toInt(),
                    )
                if (n <= 0) throw java.io.EOFException("视频分段意外结束")
                rangeRemaining -= n
                if (rangeRemaining == 0) {
                    reader?.close()
                    reader = null
                }
                n
            }
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri() = uri

    override fun close() {
        try {
            reader?.close()
        } finally {
            reader = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
