package com.hpu.selfcammonitor.utils

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * 录像后处理：把识别框烙进已录制的 MP4。
 *
 * 实时录制走 CameraX VideoCapture（系统编码器直吃相机帧，没有插入点），
 * 因此录像完成后：解码 → 按时间轴叠加框 → 重新编码视频；音频轨道原样复制。
 * 全程在单线程执行器上进行，不阻塞相机/分析/编码线程，也不影响实时帧率。
 */
object VideoBoxBurner {
    private const val TAG = "VideoBoxBurner"
    private const val TIMEOUT_US = 10_000L
    // 框的有效时长：一次检出后最多持续绘制多久。
    // 原为 1500ms，框最多只画 1.5 秒就消失，短录像里常常「只有开头有框」。
    // 配合「录像期间 YOLO 常驻」把 TTL 放宽到 3000ms，
    // 让目标短暂静止或推理间隔（约 350ms/次）造成的空档都不至于让框消失。
    private const val TTL_MS = 3000L
    private const val BIT_RATE = 3_000_000
    private const val FRAME_RATE = 30
    private const val I_FRAME_INTERVAL = 1
    // 单次转码的总时限与帧数上限：codec 卡死 / 损坏文件导致主循环不退出时，
    // 主动放弃并释放单线程执行器，避免后续转码任务永久排队
    private const val MAX_BURN_DURATION_MS = 5 * 60 * 1000L
    private const val MAX_BURN_FRAMES = 5 * 60 * FRAME_RATE

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VideoBoxBurner").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 5f
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CCFF0000")
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        typeface = Typeface.DEFAULT_BOLD
    }

    /** 提交转码任务；时间轴无框则跳过（不值得付出转码成本） */
    fun submit(
        context: Context,
        uri: Uri,
        timeline: RecordingBoxTimeline,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        // 只保留 application 级 Context：转码线程耗时较长，不应持有 Service/Activity
        val appContext = context.applicationContext
        if (!timeline.hasAnyBoxes()) {
            Log.d(TAG, "时间轴无框，跳过转码: $uri")
            onDone?.invoke(false)  // 调用方本就在主线程，保持同步回调
            return
        }
        executor.execute {
            var ok = false
            try {
                ok = burn(appContext, uri, timeline)
            } catch (e: Exception) {
                Log.e(TAG, "转码异常: $uri", e)
            }
            // onDone 里会做 MediaStore 更新等收尾，统一切回主线程执行
            if (onDone != null) {
                mainHandler.post {
                    try {
                        onDone.invoke(ok)
                    } catch (e: Exception) {
                        Log.e(TAG, "onDone 回调异常: $uri", e)
                    }
                }
            }
        }
    }

    private fun burn(context: Context, uri: Uri, timeline: RecordingBoxTimeline): Boolean {
        var pfd: ParcelFileDescriptor? = null
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        val tmpFile = File.createTempFile("boxburn_", ".mp4", context.cacheDir)

        try {
            pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("无法打开录像: $uri")
            // 两个独立 extractor：单游标在同一文件上交替读视频/音频会互相干扰
            videoExtractor.setDataSource(pfd.fileDescriptor, 0L, pfd.statSize)
            audioExtractor.setDataSource(pfd.fileDescriptor, 0L, pfd.statSize)

            var videoIndex = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val f = videoExtractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                when {
                    mime.startsWith("video/") && videoIndex < 0 -> { videoIndex = i; videoFormat = f }
                    mime.startsWith("audio/") && audioFormat == null -> { audioFormat = f }
                }
            }
            if (videoIndex < 0 || videoFormat == null) throw IllegalStateException("未找到视频轨道")
            videoExtractor.selectTrack(videoIndex)

            // 音频在第二个独立 extractor 上单独选轨，避免与视频共用一个游标
            if (audioFormat != null) {
                for (i in 0 until audioExtractor.trackCount) {
                    val mime = audioExtractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) {
                        audioExtractor.selectTrack(i)
                        break
                    }
                }
            }

            val srcW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME)!!

            // 先把帧旋转到正立再画框：编码输出正立画面，rotation 元数据归零。
            // 这样检测快照（JPEG 正立空间）的框坐标可直接缩放使用，文字也不会被旋转。
            val swapDims = rotation == 90 || rotation == 270
            val outW = if (swapDims) srcH else srcW
            val outH = if (swapDims) srcW else srcH
            Log.d(
                TAG, "开始转码: 源 ${srcW}x${srcH} rot=$rotation -> 输出 ${outW}x${outH}（正立）, " +
                    "audio=${audioFormat != null}, 时间轴=${timeline.size()} 条"
            )

            // ---- 解码器：请求 flexible YUV，用 getOutputImage() 拿到 YUV_420_888 ----
            // 直接复用 extractor 的格式（保留 H.264 csd-0/csd-1），仅追加颜色格式提示
            videoFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            decoder = MediaCodec.createDecoderByType(videoMime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            // ---- 编码器：H.264 / NV12，输出正立尺寸（帧已旋转，不再依赖 rotation metadata）----
            val encFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            // 编码器必须先喂入数据才会吐出输出格式，不能在开始前等（会死锁）。
            // muxer 先建好但不 start；主循环 drain 到 INFO_OUTPUT_FORMAT_CHANGED 时
            // 一次性 addTrack(视频)+addTrack(音频) 再 start。
            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // 帧已旋到正立且框按正立坐标绘制，不再设置旋转元数据（否则框和画面会被二次旋转）
            val muxState = MuxState()

            val encInfo = MediaCodec.BufferInfo()
            val decInfo = MediaCodec.BufferInfo()
            val audioInfo = MediaCodec.BufferInfo()
            val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
            var videoInputEos = false
            var videoOutputEos = false
            var audioDone = audioFormat == null
            var frameCount = 0
            var boxedFrames = 0
            val deadlineMs = System.currentTimeMillis() + MAX_BURN_DURATION_MS

            while ((!videoOutputEos || !audioDone) &&
                System.currentTimeMillis() < deadlineMs &&
                frameCount < MAX_BURN_FRAMES
            ) {
                // ---- 视频：读包喂解码器 ----
                if (!videoInputEos) {
                    val i = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val buf = decoder.getInputBuffer(i)!!
                        buf.clear()
                        val size = videoExtractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            videoInputEos = true
                        } else {
                            decoder.queueInputBuffer(i, 0, size, videoExtractor.sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // ---- 视频：解码帧 → 旋到正立 → 按时间轴画框 → 送编码器 ----
                val d = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                if (d >= 0) {
                    val image = decoder.getOutputImage(d)
                    if (image != null) {
                        try {
                            val frame = timeline.frameAt(decInfo.presentationTimeUs / 1000L, TTL_MS)
                            // 快照框坐标在 JPEG 正立空间，直接按比例缩放到旋转后的输出尺寸
                            val boxes = frame?.boxes?.map {
                                scaleBox(it, frame.jpegWidth, frame.jpegHeight, outW, outH)
                            }
                            if (!boxes.isNullOrEmpty()) boxedFrames++
                            val nv12 = rotateBurnToNv12(
                                image, srcW, srcH, outW, outH, rotation, boxes
                            )
                            feedEncoder(encoder, nv12, decInfo.presentationTimeUs, 0)
                            frameCount++
                        } finally {
                            image.close()
                        }
                    } else {
                        // 兜底：getOutputImage() 返回 null 时丢弃该帧（避免未旋转帧混入导致画面跳变）
                        Log.w(TAG, "getOutputImage 返回 null，丢帧")
                    }
                    decoder.releaseOutputBuffer(d, false)
                    if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        videoOutputEos = true
                    }
                }

                // ---- 编码器输出 → 触发 muxer 加轨/启动 → 写视频 sample ----
                drainEncoder(encoder, encInfo, muxer, muxState, audioFormat)

                // ---- 音频：独立 extractor 原样复制（muxer 启动后才读，避免 sample 在 start 前被跳过）----
                if (muxState.started && !audioDone) {
                    audioBuf.clear()
                    val size = audioExtractor.readSampleData(audioBuf, 0)
                    if (size < 0) {
                        audioDone = true
                    } else {
                        audioInfo.set(0, size, audioExtractor.sampleTime, 0)
                        audioBuf.position(0)
                        audioBuf.limit(size)
                        muxer.writeSampleData(muxState.audioTrack, audioBuf, audioInfo)
                        audioExtractor.advance()
                    }
                }
            }

            // 循环退出只有三种原因：正常完成、总超时、超出帧数上限。
            // 后两者绝不能继续 muxer.stop() + 写回，否则会发布一个不完整的 MP4；
            // 抛异常由 submit 转成 onDone(false)，服务会发布原始视频，保证不丢录像。
            if (!videoOutputEos || !audioDone) {
                Log.w(TAG, "转码未在限制内完成（超时或超帧），放弃烙框: $uri, frames=$frameCount")
                throw IllegalStateException("VideoBoxBurner: burn loop exceeded deadline or frame limit")
            }

            // 通知编码器 EOS 并排空
            feedEncoder(encoder, ByteArray(0), 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainEncoderEos(encoder, encInfo, muxer, muxState, audioFormat)

            // 音频可能长于视频：主循环退出后把剩余音频写完
            while (!audioDone) {
                audioBuf.clear()
                val size = audioExtractor.readSampleData(audioBuf, 0)
                if (size < 0) { audioDone = true; break }
                if (muxState.started) {
                    audioInfo.set(0, size, audioExtractor.sampleTime, 0)
                    audioBuf.position(0)
                    audioBuf.limit(size)
                    muxer.writeSampleData(muxState.audioTrack, audioBuf, audioInfo)
                }
                audioExtractor.advance()
            }

            if (muxState.started) muxer.stop()
            muxer.release()
            muxer = null
            decoder.stop(); decoder.release(); decoder = null
            encoder.stop(); encoder.release(); encoder = null
            videoExtractor.release()
            audioExtractor.release()
            pfd?.close(); pfd = null

            Log.d(
                TAG, "转码完成: $frameCount 帧（$boxedFrames 帧带框）, " +
                    "${tmpFile.length()} bytes -> $uri"
            )
            // 录像仍处于 IS_PENDING=1（Finalize 后刻意未发布），此处写入后统一发布
            publish(context, uri, tmpFile)
            tmpFile.delete()
            return true
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            tmpFile.delete()
        }
    }

    /** 快照框坐标（JPEG 正立空间）按比例缩放到旋转后的输出尺寸 */
    private fun scaleBox(
        box: OverlayBox, snapW: Int, snapH: Int, outW: Int, outH: Int
    ): OverlayBox {
        val sx = outW.toFloat() / snapW.coerceAtLeast(1)
        val sy = outH.toFloat() / snapH.coerceAtLeast(1)
        return OverlayBox(
            x1 = (box.x1 * sx).toInt().coerceIn(0, outW),
            y1 = (box.y1 * sy).toInt().coerceIn(0, outH),
            x2 = (box.x2 * sx).toInt().coerceIn(0, outW),
            y2 = (box.y2 * sy).toInt().coerceIn(0, outH),
            label = box.label,
            confidence = box.confidence
        )
    }

    /**
     * 无框帧快速路径：直接在 YUV 平面层面旋转到正立，输出 NV12。
     * 纯字节拷贝，跳过 YUV→RGB→NV12 的浮点往返（每帧省两次全像素色彩转换）。
     * 支持 0/90/180/270；rowStride/pixelStride 通用处理 I420 与 NV12 两种平面布局。
     */
    private fun rotateYuvToNv12(
        image: Image, srcW: Int, srcH: Int, outW: Int, outH: Int, rotation: Int
    ): ByteArray {
        val out = ByteArray(outW * outH * 3 / 2)
        val ySize = outW * outH
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer; val yRow = yPlane.rowStride; val yPix = yPlane.pixelStride
        val uBuf = uPlane.buffer; val uRow = uPlane.rowStride; val uPix = uPlane.pixelStride
        val vBuf = vPlane.buffer; val vRow = vPlane.rowStride; val vPix = vPlane.pixelStride
        val rot = ((rotation % 360) + 360) % 360
        val cW = srcW / 2; val cH = srcH / 2
        val outCW = outW / 2; val outCH = outH / 2

        // Y 平面：给定输出(x,y)反解源坐标（when 提到循环内但为常量分支，JIT 会内联）
        for (y in 0 until outH) {
            val rowBase = y * outW
            for (x in 0 until outW) {
                val srcX: Int
                val srcY: Int
                when (rot) {
                    90 -> { srcX = y; srcY = srcH - 1 - x }
                    180 -> { srcX = srcW - 1 - x; srcY = srcH - 1 - y }
                    270 -> { srcX = srcW - 1 - y; srcY = x }
                    else -> { srcX = x; srcY = y }
                }
                out[rowBase + x] = yBuf.get(srcY * yRow + srcX * yPix)
            }
        }

        // UV 平面：色度是亮度的 1/2，输出 NV12 交错 U/V
        for (cy in 0 until outCH) {
            for (cx in 0 until outCW) {
                val srcX: Int
                val srcY: Int
                when (rot) {
                    90 -> { srcX = cy; srcY = cH - 1 - cx }
                    180 -> { srcX = cW - 1 - cx; srcY = cH - 1 - cy }
                    270 -> { srcX = cW - 1 - cy; srcY = cx }
                    else -> { srcX = cx; srcY = cy }
                }
                val o = ySize + cy * outW + cx * 2
                out[o] = uBuf.get(srcY * uRow + srcX * uPix)
                out[o + 1] = vBuf.get(srcY * vRow + srcX * vPix)
            }
        }
        return out
    }

    /**
     * YUV_420_888 解码帧 → 顺时针旋转 rotation → 画框 → NV12 输出。
     *
     * 无框帧走 [rotateYuvToNv12] 快速路径（YUV 层面旋转）；
     * 带框帧才走 RGB 中间态：YUV→RGB → Matrix 旋正 → 画框（文字正立）→ RGB→NV12。
     * 框坐标已是正立空间，无需再做逆旋转。
     */
    private fun rotateBurnToNv12(
        image: Image, srcW: Int, srcH: Int, outW: Int, outH: Int,
        rotation: Int, boxes: List<OverlayBox>?
    ): ByteArray {
        if (boxes.isNullOrEmpty()) {
            return rotateYuvToNv12(image, srcW, srcH, outW, outH, rotation)
        }
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        // 1) YUV420 → 源方向 RGB bitmap
        val srcArgb = IntArray(srcW * srcH)
        for (j in 0 until srcH) {
            val uvRow = j / 2
            for (i in 0 until srcW) {
                val yv = (yBuf.get(j * yRow + i * yPix).toInt() and 0xFF) - 16
                val uvCol = i / 2
                val u = (uBuf.get(uvRow * uRow + uvCol * uPix).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvRow * vRow + uvCol * vPix).toInt() and 0xFF) - 128
                val r = (1.164f * yv + 1.596f * v).toInt().coerceIn(0, 255)
                val g = (1.164f * yv - 0.391f * u - 0.813f * v).toInt().coerceIn(0, 255)
                val b = (1.164f * yv + 2.018f * u).toInt().coerceIn(0, 255)
                srcArgb[j * srcW + i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }
        val srcBitmap = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
        srcBitmap.setPixels(srcArgb, 0, srcW, 0, 0, srcW, srcH)

        // 2) 旋到正立（rotation 是顺时针角度，Matrix.postRotate 同为顺时针）
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val bitmap = if (rotation % 360 == 0) {
            srcBitmap
        } else {
            val rotated = Bitmap.createBitmap(srcBitmap, 0, 0, srcW, srcH, matrix, true)
            srcBitmap.recycle()
            rotated
        }

        // 3) 在正立 bitmap 上画框（坐标已是正立空间，文字正立）
        if (!boxes.isNullOrEmpty()) {
            val canvas = Canvas(bitmap)
            for (b in boxes) {
                canvas.drawRect(
                    b.x1.toFloat(), b.y1.toFloat(), b.x2.toFloat(), b.y2.toFloat(), boxPaint
                )
                val label = "${b.label} ${(b.confidence * 100).toInt()}%"
                val ly = (b.y1 - 8f).coerceAtLeast(36f)
                val labelWidth = labelPaint.measureText(label) + 12f
                canvas.drawRect(b.x1.toFloat(), ly - 36f, b.x1 + labelWidth, ly + 6f, labelBgPaint)
                canvas.drawText(label, b.x1.toFloat() + 6f, ly, labelPaint)
            }
        }

        // 4) 正立 ARGB → NV12（尺寸 outW x outH）
        val argb = IntArray(outW * outH)
        bitmap.getPixels(argb, 0, outW, 0, 0, outW, outH)
        bitmap.recycle()
        val out = ByteArray(outW * outH * 3 / 2)
        val ySize = outW * outH
        var uvIdx = ySize
        for (j in 0 until outH) {
            for (i in 0 until outW) {
                val c = argb[j * outW + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val yv = (0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(16, 235)
                out[j * outW + i] = yv.toByte()
                if ((j and 1) == 0 && (i and 1) == 0) {
                    val u = (128 - 0.169f * r - 0.331f * g + 0.5f * b).toInt().coerceIn(0, 255)
                    val v = (128 + 0.5f * r - 0.419f * g - 0.081f * b).toInt().coerceIn(0, 255)
                    out[uvIdx++] = u.toByte()
                    out[uvIdx++] = v.toByte()
                }
            }
        }
        return out
    }

    private fun feedEncoder(encoder: MediaCodec, data: ByteArray, ptsUs: Long, flags: Int) {
        var index = encoder.dequeueInputBuffer(TIMEOUT_US)
        var retry = 0
        while (index < 0 && retry < 3) {
            index = encoder.dequeueInputBuffer(TIMEOUT_US)
            retry++
        }
        if (index < 0) {
            Log.w(TAG, "编码器输入缓冲不可用，丢弃一帧")
            return
        }
        val buf = encoder.getInputBuffer(index)!!
        buf.clear()
        if (data.isNotEmpty()) buf.put(data)
        encoder.queueInputBuffer(index, 0, data.size, ptsUs, flags)
    }

    /** muxer 轨道号与启动状态：编码器输出格式就绪后才能 addTrack + start */
    private class MuxState {
        var videoTrack = -1
        var audioTrack = -1
        var started = false
    }

    /** 编码器吐出格式时加轨并启动 muxer（所有 addTrack 必须在 start 前完成） */
    private fun ensureMuxerStarted(
        muxer: MediaMuxer, state: MuxState, encoder: MediaCodec, audioFormat: MediaFormat?
    ) {
        if (state.started) return
        state.videoTrack = muxer.addTrack(encoder.outputFormat)
        if (audioFormat != null) state.audioTrack = muxer.addTrack(audioFormat)
        muxer.start()
        state.started = true
        Log.d(TAG, "muxer 已启动: videoTrack=${state.videoTrack}, audioTrack=${state.audioTrack}")
    }

    private fun drainEncoder(
        encoder: MediaCodec, info: MediaCodec.BufferInfo, muxer: MediaMuxer,
        state: MuxState, audioFormat: MediaFormat?
    ) {
        while (true) {
            when (val index = encoder.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    ensureMuxerStarted(muxer, state, encoder, audioFormat)
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> {
                    if (index < 0) return
                    if (!state.started) ensureMuxerStarted(muxer, state, encoder, audioFormat)
                    writeEncoded(encoder, index, info, muxer, state.videoTrack)
                }
            }
        }
    }

    private fun drainEncoderEos(
        encoder: MediaCodec, info: MediaCodec.BufferInfo, muxer: MediaMuxer,
        state: MuxState, audioFormat: MediaFormat?
    ) {
        val deadline = System.currentTimeMillis() + 5000L
        var eos = false
        while (!eos && System.currentTimeMillis() < deadline) {
            when (val index = encoder.dequeueOutputBuffer(info, 100_000L)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    ensureMuxerStarted(muxer, state, encoder, audioFormat)
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> {
                    if (index >= 0) {
                        if (!state.started) ensureMuxerStarted(muxer, state, encoder, audioFormat)
                        writeEncoded(encoder, index, info, muxer, state.videoTrack)
                        eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            }
        }
    }

    private fun writeEncoded(
        encoder: MediaCodec, index: Int, info: MediaCodec.BufferInfo,
        muxer: MediaMuxer, track: Int
    ) {
        val buf = encoder.getOutputBuffer(index)
        if (buf != null && info.size > 0 &&
            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
        ) {
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            muxer.writeSampleData(track, buf, info)
        }
        encoder.releaseOutputBuffer(index, false)
    }

    /** 用转码后的临时文件覆盖仍为 IS_PENDING 的 MediaStore 录像，并发布到相册 */
    private fun publish(context: Context, uri: Uri, tmpFile: File) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            tmpFile.inputStream().use { it.copyTo(out, 64 * 1024) }
        } ?: throw IllegalStateException("无法写入录像: $uri")
        // 覆盖写入后显式同步实际大小：A12 已移除 updateDuration() 里把 SIZE 写成 0 的
        // 错误逻辑，SIZE 由系统与此处共同维护，保证带框录像发布后主界面"录像存储"
        // 与列表大小显示准确（否则仍是转码前原始文件的大小）
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
            put(MediaStore.Video.Media.SIZE, tmpFile.length())
        }
        context.contentResolver.update(uri, values, null, null)
        Log.d(TAG, "已发布带框录像: $uri, size=${tmpFile.length()}")
    }
}
