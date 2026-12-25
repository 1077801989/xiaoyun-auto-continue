package com.xiaoyun.autocontinue

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

class ScreenCaptureService : Service() {
    companion object {
        const val ACTION_START = "com.xiaoyun.autocontinue.START_CAPTURE"
        const val ACTION_STOP = "com.xiaoyun.autocontinue.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_ID = "xiaoyun_screen_capture"
        private const val NOTIFICATION_ID = 7312
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val recognizerDelegate = lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val recognizer by recognizerDelegate
    @Volatile private var processing = false
    @Volatile private var captureSession = 0L
    private var lastFrameAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                       else intent.getParcelableExtra(EXTRA_RESULT_DATA)
            if (resultCode == Activity.RESULT_OK && data != null && projection == null) {
                try {
                    startCapture(resultCode, data)
                } catch (e: Exception) {
                    AutoState.log("屏幕视觉识别启动失败：${e.localizedMessage ?: e.javaClass.simpleName}")
                    stopCapture()
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("小云屏幕视觉识别正在运行")
            .setContentText("仅在本机分析屏幕；点击小云中的停止按钮可结束")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, notification)

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        VisualState.screenWidth = width
        VisualState.screenHeight = height

        captureSession++
        val session = captureSession
        worker = HandlerThread("XiaoYunVisualOCR").also { it.start() }
        workerHandler = Handler(worker!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader!!.setOnImageAvailableListener({ reader ->
            if (session != captureSession) return@setOnImageAvailableListener
            val frame = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            processLatestFrame(frame, session)
        }, workerHandler)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                AutoState.log("系统屏幕捕获授权已结束")
                stopCapture()
                stopSelf()
            }
        }, workerHandler)
        virtualDisplay = projection?.createVirtualDisplay(
            "XiaoYunVisualDisplay", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, workerHandler
        ) ?: throw IllegalStateException("系统未能创建屏幕虚拟显示")
        VisualState.captureRunning = true
        AutoState.log("屏幕视觉识别已启动：本机 OCR + 蓝色控件候选分析")
    }

    private fun processLatestFrame(image: Image?, session: Long) {
        if (session != captureSession || !VisualState.captureRunning) { image?.close(); return }
        if (image == null) return
        if (!ChatAccessibilityService.chatGptVisible) { image.close(); return }
        val now = System.currentTimeMillis()
        if (processing || now - lastFrameAt < 1600L) { image.close(); return }
        processing = true
        lastFrameAt = now
        try {
            val bitmap = imageToBitmap(image)
            image.close()
            val candidate = findBlueCandidate(bitmap)
            val input = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(input)
                .addOnSuccessListener { result ->
                    if (session != captureSession || !VisualState.captureRunning) return@addOnSuccessListener
                    val text = result.text
                    // Locate the actual OCR word on the popup, not an unrelated blue
                    // region elsewhere on screen. The accessibility service will only
                    // tap this fresh, same-frame candidate when the context-limit text
                    // is also present.
                    val newChatCandidate = findContextPopupNewChatBounds(result)
                    VisualState.update(text, candidate, newChatCandidate, bitmap.width, bitmap.height)
                    if (text.isNotBlank()) {
                        val compact = text.replace('\n', ' ').take(240)
                        AutoState.logOncePerChange("视觉识别文字：$compact")
                    }
                    if (candidate != null) AutoState.logOncePerChange("视觉引擎发现蓝色按钮候选区域：${candidate.left},${candidate.top},${candidate.right},${candidate.bottom}")
                    ChatAccessibilityService.onVisualAnalysisUpdated()
                }
                .addOnFailureListener {
                    if (session == captureSession) {
                        VisualState.blueButtonCandidate = null
                        VisualState.newChatButtonCandidate = null
                        AutoState.logOncePerChange("视觉文字识别失败：${it.localizedMessage ?: "未知错误"}")
                    }
                }
                .addOnCompleteListener { bitmap.recycle(); if (session == captureSession) processing = false }
        } catch (e: Exception) {
            try { image.close() } catch (_: Exception) {}
            processing = false
            AutoState.log("视觉帧处理异常：${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val argb = PixelBufferConverter.rgbaToArgb(
            bytes, image.width, image.height, plane.rowStride, plane.pixelStride
        )
        return Bitmap.createBitmap(argb, image.width, image.height, Bitmap.Config.ARGB_8888)
    }

    /**
     * Locate the popup action only when OCR finds both the explicit context-limit
     * warning and "新聊天" in the same fresh frame and spatially close together.
     * ML Kit may split a dialog into multiple text blocks, so use bounded geometry
     * rather than requiring one block; this also rejects a distant page-header label.
     */
    private fun findContextPopupNewChatBounds(result: com.google.mlkit.vision.text.Text): android.graphics.Rect? {
        val warningRects = mutableListOf<android.graphics.Rect>()
        val actionRects = mutableListOf<android.graphics.Rect>()
        for (block in result.textBlocks) {
            val blockText = block.text.lowercase().replace(" ", "")
            val hasContextWarning = blockText.contains("上下文窗口已达上限") ||
                (blockText.contains("contextwindow") &&
                    listOf("maximum", "exceeded", "too long", "limit").any { blockText.contains(it) })
            if (hasContextWarning) block.boundingBox?.let { warningRects.add(android.graphics.Rect(it)) }
            for (line in block.lines) {
                val label = line.text.replace(" ", "").lowercase()
                if (label.contains("新聊天") || label.contains("新对话") ||
                    label.contains("newchat") || label.contains("startanewchat")) {
                    line.boundingBox?.let { if (it.width() >= 8 && it.height() >= 8) actionRects.add(android.graphics.Rect(it)) }
                }
            }
        }
        val maxVerticalGap = (VisualState.screenHeight * 0.35f).toInt().coerceAtLeast(160)
        val maxHorizontalGap = (VisualState.screenWidth * 0.45f).toInt().coerceAtLeast(180)
        for (warning in warningRects) {
            for (action in actionRects) {
                val dx = kotlin.math.abs(warning.centerX() - action.centerX())
                val dy = kotlin.math.abs(warning.centerY() - action.centerY())
                if (dx <= maxHorizontalGap && dy <= maxVerticalGap) return action
            }
        }
        return null
    }

    /** Conservative color-blob heuristic; candidate is never acted on unless a pending send is verified. */
    private fun findBlueCandidate(bitmap: Bitmap): android.graphics.Rect? {
        // The ChatGPT composer send control is expected in the lower-right region.
        // Keep the search region narrow to avoid unrelated blue text/buttons.
        val x0 = (bitmap.width * 0.70f).toInt()
        val y0 = (bitmap.height * 0.72f).toInt()
        val step = 2
        var minX = bitmap.width; var minY = bitmap.height; var maxX = 0; var maxY = 0; var count = 0
        var y = y0
        while (y < bitmap.height) {
            var x = x0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                val r = android.graphics.Color.red(c)
                val g = android.graphics.Color.green(c)
                val b = android.graphics.Color.blue(c)
                if (b > 125 && b > r * 1.30 && b > g * 1.08 && (b - r) > 35) {
                    minX = minOf(minX, x); maxX = maxOf(maxX, x)
                    minY = minOf(minY, y); maxY = maxOf(maxY, y)
                    count++
                }
                x += step
            }
            y += step
        }
        if (count < 18 || minX == bitmap.width) return null
        val w = maxX - minX + 1; val h = maxY - minY + 1
        if (w !in 12..180 || h !in 12..180 || w.toFloat() / h !in 0.45f..2.2f) return null
        // Reject broad blue bars and very low screen-edge noise.
        if (w > bitmap.width * 0.22f || h > bitmap.height * 0.16f) return null
        return android.graphics.Rect(minX, minY, maxX + 1, maxY + 1)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "小云屏幕识别", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun stopCapture() {
        captureSession++ // Ignore callbacks from every frame submitted by the old session.
        processing = false
        VisualState.captureRunning = false
        VisualState.blueButtonCandidate = null
        VisualState.newChatButtonCandidate = null
        VisualState.latestText = ""
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        val oldProjection = projection
        projection = null
        // onStop may call this method; nulling the field first makes cleanup idempotent.
        try { oldProjection?.stop() } catch (_: Exception) {}
        worker?.quitSafely()
        worker = null
        workerHandler = null
        if (recognizerDelegate.isInitialized()) {
            try { recognizer.close() } catch (_: Exception) {}
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        AutoState.log("屏幕视觉识别已停止")
    }

    override fun onDestroy() { stopCapture(); super.onDestroy() }
}
