package com.toromame.edcbtsviewer

import android.content.Context
import android.os.Handler
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.util.ArrayList

/**
 * MPEG-1/2映像のソフトウェアデコーダ (FFmpeg libavcodec, LGPL-2.1+)。
 * 端末にハードウェアデコーダが無い場合のフォールバック用レンダラー。
 * MediaCodecVideoRendererの後ろに置くため、HWデコーダがあればそちらが優先される。
 */
object Mpeg2Sw {
    val available: Boolean = try {
        System.loadLibrary("mpeg2sw")
        true
    } catch (e: Throwable) {
        false
    }

    external fun nativeInit(threads: Int): Long
    external fun nativeReset(handle: Long)
    /** 戻り値: [status(0=フレーム有,1=無,-1=エラー), width, height, slot, ptsUs] */
    external fun nativeDecode(handle: Long, input: ByteBuffer, length: Int, ptsUs: Long): LongArray
    external fun nativeRender(handle: Long, slot: Int, surface: Surface, maxWidth: Int, maxHeight: Int): Int
    @Volatile var targetWidth = 0
    @Volatile var targetHeight = 0
    external fun nativeReleaseFrame(handle: Long, slot: Int)
    external fun nativeClose(handle: Long)
}

class Mpeg2SwDecoderException(message: String, cause: Throwable? = null) :
    DecoderException(message, cause)

@UnstableApi
class Mpeg2SwDecoder(
    numInputBuffers: Int,
    numOutputBuffers: Int,
    initialInputBufferSize: Int
) : SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, Mpeg2SwDecoderException>(
    @Suppress("UNCHECKED_CAST")
    (arrayOfNulls<DecoderInputBuffer>(numInputBuffers) as Array<DecoderInputBuffer>),
    @Suppress("UNCHECKED_CAST")
    (arrayOfNulls<VideoDecoderOutputBuffer>(numOutputBuffers) as Array<VideoDecoderOutputBuffer>)
) {
    private var handle: Long = 0
    @Volatile private var outputMode: Int = C.VIDEO_OUTPUT_MODE_NONE

    init {
        if (!Mpeg2Sw.available) throw Mpeg2SwDecoderException("mpeg2sw native library unavailable")
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        handle = Mpeg2Sw.nativeInit(threads)
        if (handle == 0L) throw Mpeg2SwDecoderException("Failed to initialize MPEG-2 SW decoder")
        setInitialInputBufferSize(initialInputBufferSize)
    }

    override fun getName(): String = "ffmpeg-mpeg2video-sw"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer(): VideoDecoderOutputBuffer =
        VideoDecoderOutputBuffer { releaseOutputBuffer(it) }

    override fun releaseOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        val slot = outputBuffer.decoderPrivate
        if (slot >= 0 && handle != 0L) Mpeg2Sw.nativeReleaseFrame(handle, slot)
        outputBuffer.decoderPrivate = -1
        super.releaseOutputBuffer(outputBuffer)
    }

    override fun createUnexpectedDecodeException(error: Throwable): Mpeg2SwDecoderException =
        Mpeg2SwDecoderException("Unexpected MPEG-2 SW decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: VideoDecoderOutputBuffer,
        reset: Boolean
    ): Mpeg2SwDecoderException? {
        if (reset && handle != 0L) Mpeg2Sw.nativeReset(handle)
        outputBuffer.decoderPrivate = -1
        val inputData = inputBuffer.data ?: run {
            outputBuffer.shouldBeSkipped = true
            return null
        }
        val result = Mpeg2Sw.nativeDecode(handle, inputData, inputData.limit(), inputBuffer.timeUs)
        val status = result[0]
        if (status < 0) return Mpeg2SwDecoderException("MPEG-2 SW decode error")
        if (status != 0L) {
            // Bフレーム並び替え待ち等でまだ出力フレームが無い
            outputBuffer.shouldBeSkipped = true
            return null
        }
        val width = result[1].toInt()
        val height = result[2].toInt()
        val slot = result[3].toInt()
        val ptsUs = result[4]
        if (!isAtLeastOutputStartTimeUs(ptsUs)) {
            if (slot >= 0) Mpeg2Sw.nativeReleaseFrame(handle, slot)
            outputBuffer.shouldBeSkipped = true
            return null
        }
        outputBuffer.init(ptsUs, outputMode, null)
        outputBuffer.initForPrivateFrame(width, height)
        outputBuffer.decoderPrivate = slot
        outputBuffer.format = inputBuffer.format
        return null
    }

    fun setOutputMode(mode: Int) { outputMode = mode }

    fun renderToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        val slot = outputBuffer.decoderPrivate
        if (slot < 0 || handle == 0L) return
        Mpeg2Sw.nativeRender(handle, slot, surface, Mpeg2Sw.targetWidth, Mpeg2Sw.targetHeight)
    }

    override fun release() {
        super.release()
        if (handle != 0L) {
            Mpeg2Sw.nativeClose(handle)
            handle = 0
        }
    }
}

@UnstableApi
class Mpeg2SwVideoRenderer(
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int
) : DecoderVideoRenderer(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify) {

    private var decoder: Mpeg2SwDecoder? = null

    override fun getName(): String = "Mpeg2SwVideoRenderer"

    override fun supportsFormat(format: Format): Int {
        if (!Mpeg2Sw.available) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        val mime = format.sampleMimeType
        if (!MimeTypes.VIDEO_MPEG2.equals(mime, ignoreCase = true) &&
            !MimeTypes.VIDEO_MPEG.equals(mime, ignoreCase = true)
        ) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        return RendererCapabilities.create(
            C.FORMAT_HANDLED,
            RendererCapabilities.ADAPTIVE_SEAMLESS,
            RendererCapabilities.TUNNELING_NOT_SUPPORTED,
            RendererCapabilities.HARDWARE_ACCELERATION_NOT_SUPPORTED
        )
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?
    ): Mpeg2SwDecoder {
        val initialSize = if (format.maxInputSize != Format.NO_VALUE) format.maxInputSize
            else DEFAULT_INPUT_BUFFER_SIZE
        val dec = Mpeg2SwDecoder(NUM_INPUT_BUFFERS, NUM_OUTPUT_BUFFERS, initialSize)
        decoder = dec
        return dec
    }

    override fun renderOutputBufferToSurface(
        outputBuffer: VideoDecoderOutputBuffer,
        surface: Surface
    ) {
        val dec = decoder ?: throw Mpeg2SwDecoderException("decoder not initialized")
        dec.renderToSurface(outputBuffer, surface)
        outputBuffer.release()
    }

    override fun setDecoderOutputMode(outputMode: Int) {
        decoder?.setOutputMode(outputMode)
    }

    override fun canReuseDecoder(
        decoderName: String,
        oldFormat: Format,
        newFormat: Format
    ): DecoderReuseEvaluation = DecoderReuseEvaluation(
        decoderName, oldFormat, newFormat,
        DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION, 0
    )

    companion object {
        private const val NUM_INPUT_BUFFERS = 4
        private const val NUM_OUTPUT_BUFFERS = 6
        private const val DEFAULT_INPUT_BUFFER_SIZE = 1024 * 1024
    }
}

/** MediaCodec (HW) を優先し、MPEG-2 SWレンダラーを後ろに追加するファクトリ。 */
@UnstableApi
class Mpeg2SwRenderersFactory(
    context: Context,
    /** HWデコーダがエラーになった場合の再試行用: H.264/H.265はSWデコーダを優先 */
    private val preferSoftwareVideo: Boolean = false
) : DefaultRenderersFactory(context) {
    init {
        // MPEG-1/2のMediaCodecソフトウェアデコーダ (c2.android.*等) は遅いので除外し、
        // HWが無ければ同梱FFmpeg SWデコーダへ落とす。他コーデックは既定どおり。
        setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val infos = MediaCodecUtil.getDecoderInfos(
                mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            when {
                MimeTypes.VIDEO_MPEG2.equals(mimeType, true) ||
                    MimeTypes.VIDEO_MPEG.equals(mimeType, true) ->
                    infos.filter { it.hardwareAccelerated && !it.softwareOnly }
                preferSoftwareVideo &&
                    (MimeTypes.VIDEO_H264.equals(mimeType, true) ||
                        MimeTypes.VIDEO_H265.equals(mimeType, true)) ->
                    infos.sortedByDescending { it.softwareOnly }
                else -> infos
            }
        }
    }
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>
    ) {
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out
        )
        if (Mpeg2Sw.available) {
            out.add(
                Mpeg2SwVideoRenderer(
                    allowedVideoJoiningTimeMs, eventHandler, eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
                )
            )
        }
    }
}
