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
import com.vtranslate.live.data.NarrowContextEngine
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LiveTranslateForegroundService : Service() {

    private data class OcrEvent(val rawText: String, val requestId: Long, val timestamp: Long)

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null

    private lateinit var settingsRepo: SettingsRepository
    private val geminiClient = GeminiPoolClient()
    private lateinit var overlayController: FloatingOverlayController
    private lateinit var ttsSpeaker: TtsAudioDuckerSpeaker

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var audioRecord: AudioRecord? = null

    private val isTtsSpeaking = AtomicBoolean(false)
    private val requestCounter = AtomicLong(0L)
    private val latestOcrRequestId = AtomicLong(0L)
    private val lastDisplayedRequestId = AtomicLong(0L)
    private val lastRawOcrText = AtomicReference("")
    private val lastRawOcrTime = AtomicLong(0L)
    private var sessionStartEpochMs: Long = 0L

    private val ocrEventChannel = Channel<OcrEvent>(Channel.CONFLATED)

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
    requestCounter.set(0L)
    latestOcrRequestId.set(0L)
    lastDisplayedRequestId.set(0L)
    lastRawOcrText.set("")
    lastRawOcrTime.set(0L)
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

    while (ocrEventChannel.tryReceive().isSuccess) { /* drain */ }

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
    val prevLumaRef = AtomicReference<ByteArray?>(null)
    var ocrJob: Job? = null

    lastRawOcrText.set("")
    lastRawOcrTime.set(0L)

    val workerJob = serviceScope.launch { runTranslationWorker() }

    try {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val density = dm.densityDpi.coerceAtLeast(160)

        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "VTranslateLiveOCR",
            screenW, screenH, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )

        while (serviceScope.isActive && LiveSessionStateBus.isRunning.value) {
            val cfg = cachedConfig
            val intervalMs = (1000f / cfg.sampleFps.coerceIn(3.0f, 10.0f)).toLong()

            if (LiveSessionStateBus.isPaused.value) {
                delay(120L)
                continue
            }

            if (recognizer == null || currentLangKey != cfg.sourceLanguage) {
                recognizer?.close()
                recognizer = buildMlKitRecognizer(cfg.sourceLanguage)
                currentLangKey = cfg.sourceLanguage
            }

            if (ocrJob?.isActive == true) {
                delay(30L)
                continue
            }

            val cropBmp = acquireCroppedScreenBitmap(reader, cfg)
            if (cropBmp == null) {
                delay(intervalMs)
                continue
            }

            val currentRecognizer = recognizer
            ocrJob = serviceScope.launch(Dispatchers.Default) {
                try {
                    val currLuma = sampleBitmapLuma(cropBmp)
                    val prevLuma = prevLumaRef.get()
                    val lumaDiff = TextDeduplicator.meanLumaDifference(prevLuma, currLuma)
                    if (prevLuma != null && lumaDiff < 0.15) {
                        return@launch
                    }
                    prevLumaRef.set(currLuma)

                    val ocrBmp = downscaleForOcr(cropBmp)
                    val inputImg = InputImage.fromBitmap(ocrBmp, 0)
                    val visionText = currentRecognizer.process(inputImg).await()
                    if (ocrBmp !== cropBmp) ocrBmp.recycle()

                    val rawText = visionText.textBlocks
                        .sortedBy { it.boundingBox?.top ?: 0 }
                        .joinToString(" ") { it.text.trim() }
                        .trim()

                    if (rawText.isNotBlank() && isNewSubtitle(rawText)) {
                        val id = requestCounter.incrementAndGet()
                        latestOcrRequestId.set(id)
                        overlayController.updateSubtitles(rawText, "…")
                        ocrEventChannel.trySend(OcrEvent(rawText, id, System.currentTimeMillis()))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LiveSessionStateBus.log("⚠️ OCR: ${e.message}")
                } finally {
                    cropBmp.recycle()
                }
            }

            delay(intervalMs)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        LiveSessionStateBus.log("⚠️ Lỗi OCR loop: ${e.message}")
    } finally {
        workerJob.cancel()
        ocrJob?.cancel()
        recognizer?.close()
    }
}

private fun isNewSubtitle(text: String): Boolean {
    val last = lastRawOcrText.get()
    val lastTime = lastRawOcrTime.get()
    val now = System.currentTimeMillis()

    if (text == last) return false
    if (now - lastTime < 120L) return false

    val diff = countDiff(last, text)
    if (last.isNotEmpty() && diff < 2 && text.length > 3) return false

    lastRawOcrText.set(text)
    lastRawOcrTime.set(now)
    return true
}

private fun countDiff(a: String, b: String): Int {
    val minLen = minOf(a.length, b.length)
    var diff = kotlin.math.abs(a.length - b.length)
    for (i in 0 until minLen) {
        if (a[i] != b[i]) diff++
    }
    return diff
}

private suspend fun runTranslationWorker() {
    for (event in ocrEventChannel) {
        try {
            val cfg = cachedConfig
            val ctx = geminiClient.snapshotContext()
            val analysis = NarrowContextEngine.analyze(event.rawText, ctx)

            val localHit = analysis.directLocalHit
            if (localHit != null) {
                if (event.requestId == latestOcrRequestId.get()) {
                    lastDisplayedRequestId.set(event.requestId)
                    geminiClient.appendContext(analysis.cleanedSource, localHit)
                    val elapsed = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
                    LiveSessionStateBus.publishCue(event.rawText, localHit, elapsed)
                    overlayController.updateSubtitles(event.rawText, localHit)
                    if (cfg.enableTtsDubbing && !LiveSessionStateBus.isPaused.value) {
                        ttsSpeaker.enqueueSpeech(localHit, cfg.targetLanguage)
                    }
                }
                continue
            }

            val rawResult = geminiClient.translateGoogleRaw(analysis.cleanedSource, cfg)
            val raw = rawResult.getOrNull()
            if (raw.isNullOrBlank()) {
                if (event.requestId == latestOcrRequestId.get()) {
                    overlayController.updateSubtitles(event.rawText, "[Chưa dịch được]")
                }
                continue
            }

            if (event.requestId == latestOcrRequestId.get()) {
                overlayController.updateSubtitles(event.rawText, raw)
            }

            val refined = geminiClient.refineTranslation(raw, event.rawText)
            val finalOut = refined.ifBlank { raw }

            if (event.requestId == latestOcrRequestId.get()) {
                lastDisplayedRequestId.set(event.requestId)
                val elapsed = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)
                LiveSessionStateBus.publishCue(event.rawText, finalOut, elapsed)
                overlayController.updateSubtitles(event.rawText, finalOut)
                if (cfg.enableTtsDubbing && !LiveSessionStateBus.isPaused.value) {
                    ttsSpeaker.enqueueSpeech(finalOut, cfg.targetLanguage)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveSessionStateBus.log("⚠️ Worker lỗi: ${e.message}")
        }
    }
}
    private fun downscaleForOcr(src: Bitmap): Bitmap {
        val maxW = 640
        if (src.width <= maxW) return src
        val scale = maxW.toFloat() / src.width.toFloat()
        val targetH = (src.height * scale).toInt().coerceAtLeast(32)
        return Bitmap.createScaledBitmap(src, maxW, targetH, true)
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
        ttsSpeaker.stopImmediately()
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
            .setContentText("Đang dịch & lồng tiếng trực tiếp trên màn hình")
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
