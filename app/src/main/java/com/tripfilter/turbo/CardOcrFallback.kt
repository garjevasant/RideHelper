package com.vasant.cab

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 11+ AccessibilityService.takeScreenshot + ML Kit OCR fallback.
 * Used only when a driver app hides fare or Accept button text from the Accessibility tree.
 */
object CardOcrFallback {
    private const val TAG = "CardOcr"
    private const val MIN_GAP_MS = 120L
    @Volatile private var warmedUp = false

    enum class PostAcceptStatus { CONFIRMED, LOST, UNKNOWN }

    data class OcrLine(val text: String, val box: Rect)
    data class OcrMatch(
        val trip: RideParser.Trip,
        val texts: List<String>,
        val acceptRect: Rect
    )

    private val busy = AtomicBoolean(false)
    @Volatile private var lastShotAtMs = 0L
    private val ocrExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TurboOcr").apply { isDaemon = true }
    }
    private val latinClient: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val devaClient: TextRecognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun warmUp() {
        if (!isSupported() || warmedUp) return
        warmedUp = true
        ocrExec.execute {
            runCatching {
                val tiny = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                val img = InputImage.fromBitmap(tiny, 0)
                val latinTask = latinClient.process(img)
                val devaTask = devaClient.process(img)
                runCatching { Tasks.await(latinTask, 600L, TimeUnit.MILLISECONDS) }
                runCatching { Tasks.await(devaTask, 600L, TimeUnit.MILLISECONDS) }
                recycleWhenTasksComplete(tiny, latinTask, devaTask)
            }
        }
    }

    fun tryScanAsync(
        service: AccessibilityService,
        acceptWords: Array<String>,
        screenHeight: Int,
        onResult: (OcrMatch?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val now = SystemClock.uptimeMillis()
        if (now - lastShotAtMs < MIN_GAP_MS) return
        if (!busy.compareAndSet(false, true)) return
        lastShotAtMs = now
        takeAndRecognize(service, acceptWords, screenHeight, onResult)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun takeAndRecognize(
        service: AccessibilityService,
        acceptWords: Array<String>,
        screenHeight: Int,
        onResult: (OcrMatch?) -> Unit
    ) {
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ocrExec,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hwBitmap: Bitmap? = null
                        var swBitmap: Bitmap? = null
                        var ocrTasks: Array<Task<*>> = emptyArray()
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            buffer.close()
                            val src = hwBitmap ?: run {
                                onResult(null)
                                return
                            }
                            val cropTop = (src.height * 0.38f).toInt().coerceIn(0, (src.height - 64).coerceAtLeast(0))
                            val swFull = src.copy(Bitmap.Config.ARGB_8888, false) ?: run {
                                onResult(null)
                                return
                            }
                            swBitmap = if (cropTop > 0 && swFull.height > cropTop + 64) {
                                Bitmap.createBitmap(swFull, 0, cropTop, swFull.width, swFull.height - cropTop).also {
                                    swFull.recycle()
                                }
                            } else {
                                swFull
                            }
                            val (match, tasks) = recognizeFromBitmap(swBitmap, acceptWords, screenHeight, cropTop)
                            ocrTasks = tasks
                            onResult(match)
                        } catch (t: Throwable) {
                            Log.w(TAG, "OCR processing failed: ${t.javaClass.simpleName}")
                            onResult(null)
                        } finally {
                            recycleWhenTasksComplete(swBitmap, *ocrTasks)
                            runCatching { hwBitmap?.let { if (!it.isRecycled) it.recycle() } }
                            busy.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        busy.set(false)
                        onResult(null)
                    }
                }
            )
        } catch (t: Throwable) {
            busy.set(false)
            Log.w(TAG, "takeScreenshot failed: ${t.javaClass.simpleName}")
            onResult(null)
        }
    }

    fun verifyPostAcceptAsync(
        service: AccessibilityService,
        acceptWords: Array<String>,
        onResult: (PostAcceptStatus) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(PostAcceptStatus.UNKNOWN)
            return
        }
        if (!busy.compareAndSet(false, true)) {
            onResult(PostAcceptStatus.UNKNOWN)
            return
        }
        lastShotAtMs = SystemClock.uptimeMillis()
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ocrExec,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hwBitmap: Bitmap? = null
                        var swBitmap: Bitmap? = null
                        var ocrTasks: Array<Task<*>> = emptyArray()
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            buffer.close()
                            val src = hwBitmap ?: run {
                                onResult(PostAcceptStatus.UNKNOWN)
                                return
                            }
                            swBitmap = src.copy(Bitmap.Config.ARGB_8888, false) ?: run {
                                onResult(PostAcceptStatus.UNKNOWN)
                                return
                            }
                            val (texts, tasks) = extractTextLines(swBitmap)
                            ocrTasks = tasks
                            val status = when {
                                texts.any { OutcomeText.isLost(it) } -> PostAcceptStatus.LOST
                                OutcomeText.hasStrongPostAccept(texts) ||
                                    (!OutcomeText.looksLikeOffer(texts, acceptWords) && texts.any { OutcomeText.isPostAccept(it) }) ->
                                    PostAcceptStatus.CONFIRMED
                                else -> PostAcceptStatus.UNKNOWN
                            }
                            onResult(status)
                        } catch (_: Throwable) {
                            onResult(PostAcceptStatus.UNKNOWN)
                        } finally {
                            recycleWhenTasksComplete(swBitmap, *ocrTasks)
                            runCatching { hwBitmap?.let { if (!it.isRecycled) it.recycle() } }
                            busy.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        busy.set(false)
                        onResult(PostAcceptStatus.UNKNOWN)
                    }
                }
            )
        } catch (_: Throwable) {
            busy.set(false)
            onResult(PostAcceptStatus.UNKNOWN)
        }
    }

    private fun extractTextLines(bitmap: Bitmap): Pair<List<String>, Array<Task<*>>> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val lines = ArrayList<OcrLine>(32)
        val startedTasks = ArrayList<Task<*>>(2)
        val latinTask = latinClient.process(image).also(startedTasks::add)
        runCatching {
            val latinRes = Tasks.await(latinTask, 900L, TimeUnit.MILLISECONDS)
            collectLines(latinRes, lines)
        }
        if (lines.isEmpty()) {
            val devaTask = devaClient.process(image).also(startedTasks::add)
            runCatching {
                val devaRes = Tasks.await(devaTask, 900L, TimeUnit.MILLISECONDS)
                collectLines(devaRes, lines)
            }
        }
        val sorted = lines.sortedWith(compareBy<OcrLine> { it.box.centerY() }.thenBy { it.box.left }).map { it.text }
        return sorted to startedTasks.toTypedArray()
    }

    private fun recognizeFromBitmap(
        bitmap: Bitmap,
        acceptWords: Array<String>,
        screenHeight: Int,
        yOffset: Int = 0
    ): Pair<OcrMatch?, Array<Task<*>>> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val devaTask = devaClient.process(image)
        val latinTask = latinClient.process(image)
        val lines = ArrayList<OcrLine>(32)
        runCatching {
            val latinRes = Tasks.await(latinTask, 500L, TimeUnit.MILLISECONDS)
            collectLines(latinRes, lines, yOffset)
        }
        var match = parseOcrLines(lines, acceptWords, screenHeight)
        if (match == null) {
            runCatching {
                val devaRes = Tasks.await(devaTask, 250L, TimeUnit.MILLISECONDS)
                collectLines(devaRes, lines, yOffset)
            }
            if (lines.isNotEmpty()) {
                match = parseOcrLines(lines, acceptWords, screenHeight)
            }
        }
        return match to arrayOf(latinTask, devaTask)
    }

    /** Recycle only after all active ML Kit tasks release native pixel buffers. */
    private fun recycleWhenTasksComplete(bitmap: Bitmap?, vararg tasks: Task<*>) {
        if (bitmap == null) return
        val pending = tasks.filter { !it.isComplete }
        if (pending.isEmpty()) {
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            return
        }
        Tasks.whenAllComplete(pending).addOnCompleteListener(ocrExec) {
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
        }
    }

    private fun collectLines(result: Text, out: MutableList<OcrLine>, yOffset: Int = 0) {
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val txt = line.text.trim()
                if (txt.isNotEmpty() && !box.isEmpty) {
                    val shifted = if (yOffset > 0) {
                        Rect(box.left, box.top + yOffset, box.right, box.bottom + yOffset)
                    } else {
                        box
                    }
                    out.add(OcrLine(txt, shifted))
                }
            }
        }
    }

    internal fun parseOcrLines(
        rawLines: List<OcrLine>,
        acceptWords: Array<String>,
        screenHeight: Int
    ): OcrMatch? {
        if (rawLines.isEmpty()) return null
        val sorted = rawLines.sortedWith(compareBy<OcrLine> { it.box.centerY() }.thenBy { it.box.left })
        val texts = sorted.map { it.text }
        if (OutcomeText.hasStrongPostAccept(texts)) return null
        val trip = RideParser.parse(texts, acceptWords)
        if (trip.fare < 0.0) return null
        if (trip.fare >= 500.0 && trip.tripKm > 0.0 && (trip.fare / trip.tripKm) > 120.0) return null
        if (trip.fare >= 1000.0 && (!trip.hasDistances || trip.tripKm < 10.0)) return null

        val acceptLine = pickAcceptLine(sorted, acceptWords, screenHeight) ?: return null
        return OcrMatch(trip, texts, acceptLine.box)
    }

    private fun pickAcceptLine(
        lines: List<OcrLine>,
        acceptWords: Array<String>,
        screenHeight: Int
    ): OcrLine? {
        val minTop = (screenHeight * 0.25f).toInt()
        var best: OcrLine? = null
        var bestScore = Int.MIN_VALUE
        for (line in lines) {
            val txt = line.text.trim()
            if (txt.length > 32) continue
            if (ButtonText.isDecline(txt) || OutcomeText.isPending(txt) || OlaCountdown.counting(txt)) continue
            if (!ButtonText.isAccept(txt, acceptWords)) continue
            val lower = txt.lowercase(Locale.ROOT)
            if (lower.contains("terms") || lower.contains("policy")) continue
            var score = 0
            if (line.box.top >= minTop) score += 50
            if (line.box.centerY() >= (screenHeight * 0.50f).toInt()) score += 30
            if (txt.length <= 16) score += 20
            if (score > bestScore) {
                bestScore = score
                best = line
            }
        }
        return best
    }
}
