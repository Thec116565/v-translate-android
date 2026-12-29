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
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.vtranslate.live.data.GeminiPoolClient
import com.vtranslate.live.data.NarrowContextEngine
import com.vtranslate.live.data.SettingsRepository
import com.vtranslate.live.domain.CaptureMode
import com.vtranslate.live.domain.LiveConfig
import com.vtranslate.live.domain.OcrRegionPct
import com.vtranslate.live.domain.WavAudioEncoder
import com.vtranslate.live.ui.MainActivity
import kotlinx.coroutines.CancellationException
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
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LiveTranslateForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null
    private var ocrWorkerJob: Job? = null
    private var translationJob: Job? = null

    private lateinit var settingsRepo: SettingsRepository
    private lateinit var geminiClient: GeminiPoolClient
    private lateinit var overlayController: FloatingOverlayController
    private lateinit var ttsSpeaker: TtsAudioDuckerSpeaker

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var audioRecord: AudioRecord? = null

    private val isTtsSpeaking = AtomicBoolean(false)
    private val activeRequestId = AtomicLong(0L)
    private val lastCommittedText = AtomicReference("")
    private val lastCommitTime = AtomicLong(0L)
    private val lastCommitFailed = AtomicBoolean(false)
    private val latestFrame = AtomicReference<Bitmap?>(null)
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
        geminiClient = GeminiPoolClient(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val safeIntent = intent ?: return START_NOT_STICKY

        when (safeIntent.action) {
            ACTION_START -> {
                val resultCode = safeIntent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    safeIntent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    safeIntent.getParcelableExtra(EXTRA_RESULT_DATA)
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
                ttsSpeaker.baseSpeed = cfg.ttsBaseSpeed
                ttsSpeaker.basePitch = cfg.ttsPitch
                ttsSpeaker.selectedVoiceName = cfg.ttsVoiceName
                ttsSpeaker.enableDucking = cfg.enableAudioDucking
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
    activeRequestId.set(0L)
    lastCommittedText.set("")
    lastCommitTime.set(0L)
    lastCommitFailed.set(false)
    sessionStartEpochMs = System.currentTimeMillis()

    ttsSpeaker.baseSpeed = cfg.ttsBaseSpeed
    ttsSpeaker.basePitch = cfg.ttsPitch
    ttsSpeaker.selectedVoiceName = cfg.ttsVoiceName
    ttsSpeaker.enableDucking = cfg.enableAudioDucking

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
    LiveSessionStateBus.log("🚀 Đã bật Dịch Trực Tiếp (${cfg.captureMode.titleVi}) -> ${cfg.targetLanguage}")

    restartCaptureLoopOnly(cfg.captureMode)
}

private fun handleTogglePause() {
    val nextPaused = !LiveSessionStateBus.isPaused.value
    LiveSessionStateBus.setPaused(nextPaused)
    if (nextPaused) {
        ttsSpeaker.stopImmediately()
        translationJob?.cancel()
        translationJob = null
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
    ocrWorkerJob?.cancel()
    ocrWorkerJob = null
    translationJob?.cancel()
    translationJob = null
    latestFrame.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }

    runCatching { virtualDisplay?.release() }
    virtualDisplay = null
    runCatching { imageReader?.close() }
    imageReader = null
    runCatching { audioRecord?.stop() }
    runCatching { audioRecord?.release() }
    audioRecord = null

    captureJob = serviceScope.launch {
        if (mode == CaptureMode.SCREEN_OCR) {
            runScreenOcrLoop()
        } else {
            runInternalAudioLoop()
        }
    }
}

private suspend fun runScreenOcrLoop() {
    val prevLumaRef = AtomicReference<ByteArray?>(null)
    val lastCaptureTime = AtomicLong(0L)
    val dm = resources.displayMetrics
    val screenW = dm.widthPixels.coerceAtLeast(360)
    val screenH = dm.heightPixels.coerceAtLeast(640)
    val density = dm.densityDpi.coerceAtLeast(160)

    val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 3)
    imageReader = reader
    virtualDisplay = mediaProjection?.createVirtualDisplay(
        "VTranslateLiveOCR",
        screenW, screenH, density,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        reader.surface, null, null
    )

    lastCommittedText.set("")
    lastCommitTime.set(0L)
    lastCommitFailed.set(false)
    ocrWorkerJob = serviceScope.launch(Dispatchers.Default) { ocrWorkerLoop() }

    try {
        while (serviceScope.isActive && LiveSessionStateBus.isRunning.value) {
            if (LiveSessionStateBus.isPaused.value) {
                delay(50L)
                continue
            }
            val cfg = cachedConfig
            val image = reader.acquireLatestImage()
            if (image == null) {
                delay(10L)
                continue
            }
            try {
                val plane = image.planes.firstOrNull() ?: continue
                val buffer = plane.buffer
                val currLuma = sampleLumaFromBuffer(
                    buffer,
                    image.width,
                    image.height,
                    plane.rowStride,
                    plane.pixelStride,
                    cfg.ocrRegion
                )
                val diff = meanLumaDiff(prevLumaRef.get(), currLuma)
                val now = System.currentTimeMillis()
                if ((prevLumaRef.get() == null || diff >= 0.0035f) &&
                    now - lastCaptureTime.get() >= 50L
                ) {
                    prevLumaRef.set(currLuma)
                    lastCaptureTime.set(now)
                    val bmp = cropBitmapFromBuffer(
                        buffer,
                        image.width,
                        image.height,
                        plane.rowStride,
                        plane.pixelStride,
                        cfg.ocrRegion
                    )
                    if (bmp != null) {
                        val old = latestFrame.getAndSet(bmp)
                        if (old != null && !old.isRecycled) old.recycle()
                    }
                }
            } finally {
                image.close()
            }
            delay(10L)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LiveSessionStateBus.log("⚠️ OCR capture: ${e.message}")
    } finally {
        ocrWorkerJob?.cancel()
        ocrWorkerJob = null
    }
}

private suspend fun ocrWorkerLoop() {
    var currentLangKey = ""
    var recognizer: TextRecognizer? = null
    var pendingCleaned = ""
    var pendingSince = 0L

    try {
        while (serviceScope.isActive && LiveSessionStateBus.isRunning.value) {
            val bmp = latestFrame.getAndSet(null)
            if (bmp == null) {
                delay(10L)
                continue
            }
            if (LiveSessionStateBus.isPaused.value) {
                pendingCleaned = ""
                pendingSince = 0L
                if (!bmp.isRecycled) bmp.recycle()
                delay(30L)
                continue
            }
            try {
                val cfg = cachedConfig
                if (recognizer == null || currentLangKey != cfg.sourceLanguage) {
                    recognizer?.close()
                    recognizer = buildMlKitRecognizer(cfg.sourceLanguage)
                    currentLangKey = cfg.sourceLanguage
                }

                val ocrBmp = prepareBitmapForOcr(bmp)
                val inputImg = InputImage.fromBitmap(ocrBmp, 0)
                val visionText = recognizer.process(inputImg).await()
                if (ocrBmp !== bmp) ocrBmp.recycle()

                val rawText = extractSubtitleText(visionText, cfg.sourceLanguage)
                val cleaned = NarrowContextEngine.cleanOcrText(rawText)

                if (cleaned.isBlank()) {
                    pendingCleaned = ""
                    pendingSince = 0L
                    continue
                }

                val now = System.currentTimeMillis()
                val lastCommitted = lastCommittedText.get()

                if (cleaned == lastCommitted && !lastCommitFailed.get() && now - lastCommitTime.get() < 1500L) {
                    pendingCleaned = ""
                    pendingSince = 0L
                    continue
                }

                if (pendingCleaned.isEmpty() ||
                    cleaned == pendingCleaned ||
                    similarity(cleaned, pendingCleaned) >= 0.9f
                ) {
                    if (pendingCleaned.isEmpty()) {
                        pendingCleaned = cleaned
                        pendingSince = now
                    } else if (cleaned.length >= pendingCleaned.length) {
                        pendingCleaned = cleaned
                    }

                    if (now - pendingSince >= 90L) {
                        val candidate = pendingCleaned
                        pendingCleaned = ""
                        pendingSince = 0L

                        if (shouldCommitNewSubtitle(candidate)) {
                            lastCommittedText.set(candidate)
                            lastCommitTime.set(now)
                            lastCommitFailed.set(false)

                            val cached = geminiClient.peekCache(candidate, cfg)
                            if (cached != null) {
                                activeRequestId.incrementAndGet()
                                translationJob?.cancel()
                                translationJob = null
                                val elapsed = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
                                LiveSessionStateBus.publishCue(candidate, cached, elapsed)
                                overlayController.updateSubtitles(candidate, cached)
                                if (cfg.enableTtsDubbing && !LiveSessionStateBus.isPaused.value) {
                                    ttsSpeaker.enqueueSpeech(cached, cfg.targetLanguage)
                                }
                            } else {
                                val myId = activeRequestId.incrementAndGet()
                                overlayController.updateSubtitles(candidate, "…")
                                translationJob?.cancel()
                                translationJob = serviceScope.launch(Dispatchers.IO) {
                                    translateAndDisplay(candidate, myId)
                                }
                            }
                        }
                    }
                } else {
                    pendingCleaned = cleaned
                    pendingSince = now
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LiveSessionStateBus.log("⚠️ OCR: ${e.message}")
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    } finally {
        recognizer?.close()
    }
}

private suspend fun translateAndDisplay(text: String, myId: Long) {
    if (myId != activeRequestId.get()) return
    val cfg = cachedConfig
    var raw = geminiClient.translateFast(text, cfg).getOrNull()
    if (myId != activeRequestId.get() || LiveSessionStateBus.isPaused.value) return

    if (raw.isNullOrBlank()) {
        delay(300L)
        if (myId != activeRequestId.get() || LiveSessionStateBus.isPaused.value) return
        raw = geminiClient.translateFast(text, cfg).getOrNull()
    }
    if (myId != activeRequestId.get() || LiveSessionStateBus.isPaused.value) return

    if (raw.isNullOrBlank()) {
        val sync = geminiClient.translateSubtitleText(text, cfg).getOrNull()
        if (myId != activeRequestId.get() || LiveSessionStateBus.isPaused.value) return
        raw = sync
    }
    if (myId != activeRequestId.get()) return

    if (raw.isNullOrBlank()) {
        lastCommitFailed.set(true)
        overlayController.updateSubtitles(text, "[Đang thử lại...]")
        return
    }

    lastCommitFailed.set(false)
    val finalOut = NarrowContextEngine.sanitizeTranslation(raw)
    val elapsed = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
    LiveSessionStateBus.publishCue(text, finalOut, elapsed)
    overlayController.updateSubtitles(text, finalOut)

    if (cfg.enableTtsDubbing && !LiveSessionStateBus.isPaused.value) {
        ttsSpeaker.enqueueSpeech(finalOut, cfg.targetLanguage)
    }
}

private fun shouldCommitNewSubtitle(text: String): Boolean {
    val last = lastCommittedText.get()
    val now = System.currentTimeMillis()
    if (text == last) {
        return lastCommitFailed.get() && (now - lastCommitTime.get() >= 1800L)
    }
    if (last.isEmpty()) return true

    val delta = now - lastCommitTime.get()
    if (text.contains(last) && text.length > last.length) return true
    if (last.contains(text) && text.length < last.length) return false

    val sim = similarity(last, text)
    if (sim >= 0.85f && delta < 600L) return false
    if (sim >= 0.65f && delta < 200L) return false
    return true
}
    private fun similarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (a.isEmpty() || b.isEmpty()) return 0f

        val ba = bigrams(a)
        val bb = bigrams(b)
        var inter = 0
        for (x in ba) if (bb.contains(x)) inter++
        val union = ba.size + bb.size - inter
        val jaccard = if (union == 0) 0f else inter.toFloat() / union.toFloat()

        val maxLen = maxOf(a.length, b.length).toFloat()
        val lenSim = 1f - kotlin.math.abs(a.length - b.length).toFloat() / maxLen
        return jaccard * 0.6f + lenSim * 0.4f
    }

    private fun bigrams(s: String): Set<String> {
        if (s.length < 2) return setOf(s)
        val out = HashSet<String>(s.length)
        for (i in 0 until s.length - 1) {
            out.add(s.substring(i, i + 2))
        }
        return out
    }

    private fun extractSubtitleText(visionText: Text, sourceLang: String): String {
        val isCjkSource = !sourceLang.contains("Anh", true) &&
            !sourceLang.contains("Pháp", true) &&
            !sourceLang.contains("Nhật", true) &&
            !sourceLang.contains("Hàn", true)

        val parts = mutableListOf<Pair<Int, String>>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val t = line.text.trim()
                if (t.length < 1) continue
                if (NarrowContextEngine.isUiNoise(t)) continue
                if (isCjkSource) {
                    val cjk = t.count { it.code in 0x4E00..0x9FFF }
                    if (cjk == 0) continue
                    if (t.length > 2 && cjk.toFloat() / t.length < 0.30f) continue
                }
                val top = line.boundingBox?.top ?: 0
                parts.add(top to t)
            }
        }
        return parts.sortedBy { it.first }.joinToString(" ") { it.second }
    }

    private fun prepareBitmapForOcr(src: Bitmap): Bitmap {
        val maxW = 960
        if (src.width <= maxW) return src
        val scale = maxW.toFloat() / src.width.toFloat()
        val targetH = (src.height * scale).toInt().coerceAtLeast(24)
        return Bitmap.createScaledBitmap(src, maxW, targetH, true)
    }

    private fun sampleLumaFromBuffer(
        buffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        region: OcrRegionPct
    ): ByteArray {
        val x = (region.leftPct.coerceIn(0f, 0.9f) * imageWidth).toInt()
        val y = (region.topPct.coerceIn(0f, 0.9f) * imageHeight).toInt()
        val w = ((region.rightPct - region.leftPct).coerceIn(0.1f, 1f) * imageWidth).toInt()
            .coerceAtMost(imageWidth - x).coerceAtLeast(32)
        val h = ((region.bottomPct - region.topPct).coerceIn(0.05f, 1f) * imageHeight).toInt()
            .coerceAtMost(imageHeight - y).coerceAtLeast(24)

        val gridW = 32
        val gridH = 12
        val out = ByteArray(gridW * gridH)
        val cap = buffer.capacity()
        for (gy in 0 until gridH) {
            val yy = y + (gy * h / gridH)
            val rowOffset = yy * rowStride
            for (gx in 0 until gridW) {
                val xx = x + (gx * w / gridW)
                val idx = rowOffset + xx * pixelStride
                out[gy * gridW + gx] = if (idx + 2 < cap) {
                    val r = buffer.get(idx).toInt() and 0xFF
                    val g = buffer.get(idx + 1).toInt() and 0xFF
                    val b = buffer.get(idx + 2).toInt() and 0xFF
                    ((r * 30 + g * 59 + b * 11) / 100).toByte()
                } else 0
            }
        }
        return out
    }

    private fun cropBitmapFromBuffer(
        buffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        region: OcrRegionPct
    ): Bitmap? {
        return try {
            val x = (region.leftPct.coerceIn(0f, 0.9f) * imageWidth).toInt()
            val y = (region.topPct.coerceIn(0f, 0.9f) * imageHeight).toInt()
            val w = ((region.rightPct - region.leftPct).coerceIn(0.1f, 1f) * imageWidth).toInt()
                .coerceAtMost(imageWidth - x).coerceAtLeast(32)
            val h = ((region.bottomPct - region.topPct).coerceIn(0.05f, 1f) * imageHeight).toInt()
                .coerceAtMost(imageHeight - y).coerceAtLeast(24)

            val fullStrideW = rowStride / pixelStride
            val startOffset = y * rowStride
            if (startOffset + h * rowStride <= buffer.capacity()) {
                val slice = buffer.duplicate()
                slice.position(startOffset)
                val bandBmp = Bitmap.createBitmap(fullStrideW, h, Bitmap.Config.ARGB_8888)
                bandBmp.copyPixelsFromBuffer(slice)
                val cropped = Bitmap.createBitmap(bandBmp, x, 0, w.coerceAtMost(bandBmp.width - x), h)
                bandBmp.recycle()
                cropped
            } else {
                val fullSlice = buffer.duplicate()
                fullSlice.position(0)
                val fullBmp = Bitmap.createBitmap(fullStrideW, imageHeight, Bitmap.Config.ARGB_8888)
                fullBmp.copyPixelsFromBuffer(fullSlice)
                val cropped = Bitmap.createBitmap(fullBmp, x, y, w, h)
                fullBmp.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun meanLumaDiff(prev: ByteArray?, curr: ByteArray): Float {
        if (prev == null) return 1f
        if (prev.size != curr.size || curr.isEmpty()) return 1f
        var sum = 0L
        for (i in curr.indices) {
            sum += kotlin.math.abs((prev[i].toInt() and 0xFF) - (curr[i].toInt() and 0xFF))
        }
        return sum.toFloat() / (curr.size * 255f)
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
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        audioRecord = record
        record.startRecording()
        LiveSessionStateBus.log("🔊 Đang thu âm thanh nội bộ...")

        val frameSamples = 1600
        val shortBuf = ShortArray(frameSamples)
        val byteChunk = ByteArrayOutputStream()
        var speechSec = 0.0
        var silenceSec = 0.0

        try {
            while (serviceScope.isActive && LiveSessionStateBus.isRunning.value) {
                if (LiveSessionStateBus.isPaused.value) {
                    delay(200L)
                    continue
                }

                val readCount = record.read(shortBuf, 0, frameSamples)
                if (readCount <= 0) {
                    delay(30L)
                    continue
                }
                if (isTtsSpeaking.get()) continue

                val rms = WavAudioEncoder.calculateRms(shortBuf, readCount)
                val frameDur = readCount.toDouble() / sampleRate.toDouble()

                if (rms >= 300.0) {
                    appendShortsLittleEndian(byteChunk, shortBuf, readCount)
                    speechSec += frameDur
                    silenceSec = 0.0
                } else if (speechSec > 0.0) {
                    appendShortsLittleEndian(byteChunk, shortBuf, readCount)
                    silenceSec += frameDur
                }

                val shouldFlush = speechSec >= 4.6 || (speechSec >= 1.4 && silenceSec >= 0.45)
                if (shouldFlush && byteChunk.size() > 0) {
                    val pcmBytes = byteChunk.toByteArray()
                    byteChunk.reset()
                    speechSec = 0.0
                    silenceSec = 0.0

                    val cfg = settingsRepo.loadConfig()
                    val wavBytes = WavAudioEncoder.encodePcm16ToWavBytes(pcmBytes, sampleRate, 1)
                    serviceScope.launch(Dispatchers.IO) {
                        val res = geminiClient.translateAudioWav(wavBytes, cfg)
                        res.onSuccess { item ->
                            if (item.translatedText.isNotBlank()) {
                                val elapsed = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
                                LiveSessionStateBus.publishCue(item.sourceText, item.translatedText, elapsed)
                                overlayController.updateSubtitles(
                                    item.sourceText.ifBlank { "🎵 (Âm thanh)" },
                                    item.translatedText
                                )
                                if (cfg.enableTtsDubbing && !LiveSessionStateBus.isPaused.value) {
                                    ttsSpeaker.enqueueSpeech(item.translatedText, cfg.targetLanguage)
                                }
                            }
                        }.onFailure { err ->
                            LiveSessionStateBus.log("⚠️ Lỗi dịch Audio: ${err.message}")
                        }
                    }
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            audioRecord = null
        }
    }

    private fun appendShortsLittleEndian(out: ByteArrayOutputStream, samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            val v = samples[i].toInt()
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
    }

    private fun stopCaptureResources() {
        captureJob?.cancel()
        captureJob = null
        ocrWorkerJob?.cancel()
        ocrWorkerJob = null
        translationJob?.cancel()
        translationJob = null
        ttsSpeaker.stopImmediately()
        latestFrame.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        projectionCallback?.let { cb ->
            runCatching { mediaProjection?.unregisterCallback(cb) }
        }
        projectionCallback = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private fun stopLiveSession() {
        stopCaptureResources()
        overlayController.hideAll()
        LiveSessionStateBus.setRunning(false)
        LiveSessionStateBus.log("⏹ Đã dừng phiên dịch trực tiếp & trả lại âm lượng gốc.")
    }

    override fun onDestroy() {
        stopLiveSession()
        ttsSpeaker.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "V-Translate Dịch Trực Tiếp",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LiveTranslateForegroundService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_IMMUTABLE
        )
        val lockIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, LiveTranslateForegroundService::class.java).apply { action = ACTION_TOGGLE_CLICK_THROUGH },
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, LiveTranslateForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("V-Translate Live đang hoạt động")
            .setContentText("Đang dịch trực tiếp trên màn hình")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Tạm dừng/Tiếp", pauseIntent)
            .addAction(0, "Khóa/Mở chạm", lockIntent)
            .addAction(0, "Dừng", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "vtranslate_live_channel"
        const val NOTIFICATION_ID = 1008
        const val ACTION_START = "com.vtranslate.live.ACTION_START"
        const val ACTION_TOGGLE_PAUSE = "com.vtranslate.live.ACTION_TOGGLE_PAUSE"
        const val ACTION_TOGGLE_CLICK_THROUGH = "com.vtranslate.live.ACTION_TOGGLE_CLICK_THROUGH"
        const val ACTION_REFRESH_STYLE = "com.vtranslate.live.ACTION_REFRESH_STYLE"
        const val ACTION_STOP = "com.vtranslate.live.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }
}
