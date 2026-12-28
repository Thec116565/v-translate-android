package com.vtranslate.live.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.vtranslate.live.data.GeminiPoolClient
import com.vtranslate.live.data.SettingsRepository
import com.vtranslate.live.domain.CaptureMode
import com.vtranslate.live.domain.LiveConfig
import com.vtranslate.live.domain.OcrRegionPct
import com.vtranslate.live.domain.TextDeduplicator
import com.vtranslate.live.domain.WavAudioEncoder
import com.vtranslate.live.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dịch phụ đề trực tiếp kiểu Vietsub:
 * - OCR màn hình (ML Kit) + debounce ổn định chữ + latest-wins
 * - Google Translate thô + NarrowContextEngine hậu kỳ theo ngữ cảnh 5 câu
 * - Không dùng TTS để giữ tốc độ và hiển thị phụ đề chữ mượt
 */
class LiveTranslateForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null

    private lateinit var settingsRepo: SettingsRepository
    private val geminiClient = GeminiPoolClient()
    private val deduplicator = TextDeduplicator()
    private lateinit var overlayController: FloatingOverlayController
    private lateinit var ttsSpeaker: TtsAudioDuckerSpeaker

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var audioRecord: AudioRecord? = null

    private val isTtsSpeaking = AtomicBoolean(false)
    private val latestTranslateToken = AtomicLong(0L)
    private var sessionStartEpochMs: Long = 0L

    @Volatile
    private var cachedConfig: LiveConfig = LiveConfig()

    private val toolbarCallbacks = object : FloatingOverlayController.ToolbarCallbacks {
        override fun onTogglePause() = handleTogglePause()

        override fun onStop() {
            stopLiveSession()
            stopSelf()
        }

        override fun onCycleModel() {
            val cfg = cachedConfig
            val pool = cfg.flashModelPool.ifEmpty {
                listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-pro-preview")
            }
            val curIdx = pool.indexOf(cfg.preferredModel)
            val nextModel = pool[(curIdx + 1) % pool.size]
            val updated = cfg.copy(preferredModel = nextModel)
            cachedConfig = updated
            settingsRepo.saveConfig(updated)
            overlayController.updateToolbarState(
                paused = LiveSessionStateBus.isPaused.value,
                model = nextModel,
                mode = updated.captureMode,
                clickThrough = LiveSessionStateBus.clickThrough.value,
            )
            overlayController.showToastBanner("🤖 Đã chuyển sang: $nextModel")
            LiveSessionStateBus.log("🤖 Đổi model -> $nextModel")
        }

        override fun onSwitchMode() {
            val cfg = cachedConfig
            val nextMode = if (cfg.captureMode == CaptureMode.SCREEN_OCR) {
                CaptureMode.INTERNAL_AUDIO
            } else {
                CaptureMode.SCREEN_OCR
            }
            val updated = cfg.copy(captureMode = nextMode)
            cachedConfig = updated
            settingsRepo.saveConfig(updated)
            overlayController.updateToolbarState(
                paused = LiveSessionStateBus.isPaused.value,
                model = updated.preferredModel,
                mode = nextMode,
                clickThrough = LiveSessionStateBus.clickThrough.value,
            )
            overlayController.showToastBanner("🔄 Chế độ: ${nextMode.titleVi}")
            LiveSessionStateBus.log("🔄 Chuyển sang: ${nextMode.titleVi}")
            restartCaptureLoopOnly(nextMode)
        }

        override fun onToggleClickThrough() {
            val next = !LiveSessionStateBus.clickThrough.value
            val updated = cachedConfig.copy(overlayClickThrough = next)
            cachedConfig = updated
            settingsRepo.saveConfig(updated)
            overlayController.setClickThrough(next)
            overlayController.showToastBanner(if (next) "🔒 Đã khóa xuyên chạm" else "🔓 Đã mở khóa chạm")
        }

        override fun onRegionEdited(newRegion: OcrRegionPct) {
            val updated = cachedConfig.copy(ocrRegion = newRegion)
            cachedConfig = updated
            settingsRepo.saveConfig(updated)
        }
    }

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository(this)
        overlayController = FloatingOverlayController(this)
        ttsSpeaker = TtsAudioDuckerSpeaker(this) { speaking ->
            isTtsSpeaking.set(speaking)
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startLiveSession(resultCode, resultData)
                } else {
                    LiveSessionStateBus.log("❌ Chưa cấp quyền ghi màn hình MediaProjection.")
                    stopSelf()
                }
            }
            ACTION_TOGGLE_PAUSE -> handleTogglePause()
            ACTION_TOGGLE_CLICK_THROUGH -> toolbarCallbacks.onToggleClickThrough()
            ACTION_REFRESH_STYLE -> {
                val cfg = settingsRepo.loadConfig()
                cachedConfig = cfg
                overlayController.applyStyle(cfg)
                overlayController.setClickThrough(cfg.overlayClickThrough)
                overlayController.updateToolbarState(
                    paused = LiveSessionStateBus.isPaused.value,
                    model = cfg.preferredModel,
                    mode = cfg.captureMode,
                    clickThrough = cfg.overlayClickThrough,
                )
                overlayController.showOrUpdateRegionGuide(cfg.ocrRegion, LiveSessionStateBus.showRegionBox.value)
            }
            ACTION_STOP -> {
                stopLiveSession()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startLiveSession(resultCode: Int, resultData: Intent) {
        try {
            val notification = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            LiveSessionStateBus.log("❌ Lỗi Foreground Service: ${e.message}")
            stopSelf()
            return
        }

        stopCaptureResources()
        val cfg = settingsRepo.loadConfig()
        cachedConfig = cfg
        geminiClient.clearContext()
        deduplicator.reset()
        latestTranslateToken.incrementAndGet()
        sessionStartEpochMs = System.currentTimeMillis()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, resultData)
        if (proj == null) {
            LiveSessionStateBus.log("❌ Không nhận được quyền MediaProjection.")
            stopSelf()
            return
        }
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                LiveSessionStateBus.log("⏹ Hệ thống đã dừng ghi màn hình.")
                stopLiveSession()
                stopSelf()
            }
        }
        proj.registerCallback(cb, Handler(Looper.getMainLooper()))
        projectionCallback = cb
        mediaProjection = proj

        overlayController.showSubtitleOverlay(cfg)
        overlayController.showVerticalToolbar(cfg, toolbarCallbacks)
        LiveSessionStateBus.setRunning(true)
        LiveSessionStateBus.log("🚀 Vietsub đang chạy (${cfg.captureMode.titleVi}) -> ${cfg.targetLanguage}")

        restartCaptureLoopOnly(cfg.captureMode)
    }

    private fun handleTogglePause() {
        val nextPaused = !LiveSessionStateBus.isPaused.value
        LiveSessionStateBus.setPaused(nextPaused)
        if (nextPaused) {
            ttsSpeaker.stopImmediately()
            latestTranslateToken.incrementAndGet()
            LiveSessionStateBus.log("⏸ Đã tạm dừng dịch.")
        } else {
            LiveSessionStateBus.log("▶ Tiếp tục dịch.")
        }
        overlayController.updateToolbarState(
            paused = nextPaused,
            model = cachedConfig.preferredModel,
            mode = cachedConfig.captureMode,
            clickThrough = LiveSessionStateBus.clickThrough.value,
        )
    }

    private fun restartCaptureLoopOnly(mode: CaptureMode) {
        captureJob?.cancel()
        captureJob = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        latestTranslateToken.incrementAndGet()

        captureJob = serviceScope.launch {
            if (mode == CaptureMode.SCREEN_OCR) {
                runScreenOcrLoop()
            } else {
                runInternalAudioLoop()
            }
        }
    }

    private suspend fun runScreenOcrLoop() {
        var currentLangKey = ""
        var recognizer: TextRecognizer? = null
        var prevLumaSample: ByteArray? = null

        // Debounce OCR: chỉ dịch khi chữ đã ổn định giữa 2 nhịp quét
        var pendingRawText: String? = null
        var pendingSinceMs: Long = 0L
        val stableThresholdMs = 90L

        try {
            val dm = resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(360)
            val screenH = dm.heightPixels.coerceAtLeast(640)
            val density = dm.densityDpi.coerceAtLeast(160)

            val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "VTranslateLiveOCR",
                screenW,
                screenH,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )

            while (serviceScope.isActive && LiveSessionStateBus.isRunning.value) {
                val cfg = cachedConfig
                val intervalMs = (1000f / cfg.sampleFps.coerceIn(1.0f, 8.0f)).toLong()

                if (LiveSessionStateBus.isPaused.value) {
                    pendingRawText = null
                    delay(200L)
                    continue
                }

                if (recognizer == null || currentLangKey != cfg.sourceLanguage) {
                    recognizer?.close()
                    recognizer = buildMlKitRecognizer(cfg.sourceLanguage)
                    currentLangKey = cfg.sourceLanguage
                }

                val cropBmp = acquireCroppedScreenBitmap(reader, cfg)
                if (cropBmp != null) {
                    try {
                        val currLuma = sampleBitmapLuma(cropBmp)
                        val diff = TextDeduplicator.meanLumaDifference(prevLumaSample, currLuma)
                        if (diff >= 1.5) {
                            prevLumaSample = currLuma
                            val inputImg = InputImage.fromBitmap(cropBmp, 0)
                            val visionText = recognizer.process(inputImg).await()
                            val rawText = visionText.textBlocks
                                .sortedBy { it.boundingBox?.top ?: 0 }
                                .joinToString(" ") { it.text.trim() }
                                .trim()

                            if (rawText.isBlank()) {
                                pendingRawText = null
                            } else {
                                val nowMs = System.currentTimeMillis()
                                if (rawText == pendingRawText) {
                                    if (nowMs - pendingSinceMs >= stableThresholdMs) {
                                        val freshLine = deduplicator.filterNewSubtitle(rawText)
                                        if (!freshLine.isNullOrBlank()) {
                                            translateAndEmitText(freshLine, cfg)
                                            pendingRawText = null
                                        }
                                    }
                                } else {
                                    pendingRawText = rawText
                                    pendingSinceMs = nowMs
                                }
                            }
                        }
                    } finally {
                        cropBmp.recycle()
                    }
                }
                delay(intervalMs)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveSessionStateBus.log("⚠️ Lỗi quét màn hình OCR: ${e.message}")
        } finally {
            recognizer?.close()
        }
    }

    private fun acquireCroppedScreenBitmap(reader: ImageReader, cfg: LiveConfig): Bitmap? {
        val image = reader.acquireLatestImage() ?: return null
        try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride

            val r = cfg.ocrRegion
            val x = (r.leftPct.coerceIn(0f, 0.9f) * image.width).toInt()
            val y = (r.topPct.coerceIn(0f, 0.9f) * image.height).toInt()
            val w = ((r.rightPct - r.leftPct).coerceIn(0.1f, 1.0f) * image.width).toInt()
                .coerceAtMost(image.width - x).coerceAtLeast(32)
            val h = ((r.bottomPct - r.topPct).coerceIn(0.05f, 1.0f) * image.height).toInt()
                .coerceAtMost(image.height - y).coerceAtLeast(24)

            val fullStrideW = rowStride / pixelStride
            val startOffset = y * rowStride
            if (startOffset + h * rowStride <= buffer.capacity()) {
                buffer.position(startOffset)
                val bandBmp = Bitmap.createBitmap(fullStrideW, h, Bitmap.Config.ARGB_8888)
                bandBmp.copyPixelsFromBuffer(buffer.slice())
                val cropped = Bitmap.createBitmap(bandBmp, x, 0, w.coerceAtMost(bandBmp.width - x), h)
                bandBmp.recycle()
                return cropped
            }

            buffer.rewind()
            val fullBmp = Bitmap.createBitmap(fullStrideW, image.height, Bitmap.Config.ARGB_8888)
            fullBmp.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(fullBmp, x, y, w, h)
            fullBmp.recycle()
            return cropped
        } catch (_: Exception) {
            return null
        } finally {
            image.close()
        }
    }

    private fun sampleBitmapLuma(bmp: Bitmap): ByteArray {
        val stepX = (bmp.width / 32).coerceAtLeast(1)
        val stepY = (bmp.height / 12).coerceAtLeast(1)
        val out = ByteArrayOutputStream(512)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = ((r * 30 + g * 59 + b * 11) / 100).toByte()
                out.write(luma.toInt())
                x += stepX
            }
            y += stepY
        }
        return out.toByteArray()
    }

    private fun buildMlKitRecognizer(sourceLang: String): TextRecognizer {
        return when {
            sourceLang.contains("Nhật", ignoreCase = true) ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            sourceLang.contains("Hàn", ignoreCase = true) ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            sourceLang.contains("Anh", ignoreCase = true) ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            else ->
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runInternalAudioLoop() {
        val proj = mediaProjection ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            LiveSessionStateBus.log("❌ Thu âm nội bộ cần Android 10 trở lên.")
            return
        }

        val sampleRate = 16000
        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .bu
