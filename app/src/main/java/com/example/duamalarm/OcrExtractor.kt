package com.example.duamalarm

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.arabic.ArabicTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

object OcrExtractor {

    data class Word(val text: String, val rect: Rect)
    data class ExtractResult(
        val foundName: Boolean,
        val dayCells: Map<Day, String>,
        val rawText: String,
        val note: String
    )

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
    }

    suspend fun extract(context: Context, uri: Uri, nameKeyword: String): ExtractResult {
        val recognizer = TextRecognition.getClient(ArabicTextRecognizerOptions.Builder().build())
        try {
            val image = InputImage.fromFilePath(context, uri)
            val visionText = recognizer.process(image).awaitResult()

            val words = mutableListOf<Word>()
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    for (el in line.elements) {
                        val box = el.boundingBox ?: continue
                        val txt = el.text.trim()
                        if (txt.isNotEmpty()) words.add(Word(txt, box))
                    }
                }
            }
            val rawText = visionText.text

            val dayWords = mutableMapOf<Day, Word>()
            for (w in words) {
                val nt = ShiftParser.normalize(w.text)
                for (d in Day.values()) {
                    if (!dayWords.containsKey(d) && nt.contains(ShiftParser.normalize(d.label))) {
                        dayWords[d] = w
                        break
                    }
                }
            }
            if (dayWords.size < 3) {
                return ExtractResult(false, emptyMap(), rawText, "لم أتعرف على أيام الجدول (جرّب صورة أوضح)")
            }

            val pts = dayWords.values.map {
                it.rect.centerX().toDouble() to it.rect.centerY().toDouble()
            }
            val slope = fitSlope(pts)
            val avgH = dayWords.values.map { it.rect.height().toFloat() }.average().toFloat()
            val anchor = dayWords.values.first()
            val anchorX = anchor.rect.centerX().toFloat()
            val anchorY = anchor.rect.centerY().toFloat()

            val normName = ShiftParser.normalize(nameKeyword)
            val nameWord = if (normName.isEmpty()) null else words.firstOrNull {
                ShiftParser.normalize(it.text).contains(normName)
            }
            if (nameWord == null) {
                return ExtractResult(false, emptyMap(), rawText,
                    "لم أجد الاسم «$nameKeyword». جرّب كلمة بحث أخرى ثم إعادة التحليل.")
            }

            val nameX = nameWord.rect.centerX().toFloat()
            val nameY = nameWord.rect.centerY().toFloat()
            val tol = maxOf(nameWord.rect.height().toFloat(), avgH) * 1.25f

            val rowWords = words.filter { w ->
                val expectedY = nameY + slope * (w.rect.centerX() - nameX)
                abs(w.rect.centerY() - expectedY) <= tol
            }

            val nameHeader = words
                .filter { ShiftParser.normalize(it.text).contains("الاسم") }
                .minByOrNull { w ->
                    val expected = anchorY + slope * (w.rect.centerX() - anchorX)
                    abs(w.rect.centerY() - expected)
                }
                ?.takeIf { w ->
                    val expected = anchorY + slope * (w.rect.centerX() - anchorX)
                    abs(w.rect.centerY() - expected) <= avgH * 2f
                }

            val cols = dayWords.entries.sortedBy { it.value.rect.centerX() }
            val xs = cols.map { it.value.rect.centerX().toFloat() }

            val rightMostX = xs.last()
            val gap = if (xs.size >= 2) xs.last() - xs[xs.size - 2] else 200f
            val rightBound = if (nameHeader != null && nameHeader.rect.centerX().toFloat() > rightMostX) {
                (nameHeader.rect.centerX().toFloat() + rightMostX) / 2f
            } else {
                rightMostX + gap * 1.4f
            }

            val cells = mutableMapOf<Day, String>()
            for ((i, e) in cols.withIndex()) {
                val day = e.key
                val cx = xs[i]
                val left = if (i == 0) Float.NEGATIVE_INFINITY else (xs[i - 1] + cx) / 2f
                val right = if (i == cols.size - 1) rightBound else (xs[i + 1] + cx) / 2f

                val cellText = rowWords
                    .filter { it.rect.centerX() >= left && it.rect.centerX() < right }
                    .sortedByDescending { it.rect.centerX() }
                    .joinToString(" ") { it.text }
                    .trim()

                cells[day] = cellText
            }

            return ExtractResult(true, cells, rawText, "")
        } catch (e: Exception) {
            return ExtractResult(false, emptyMap(), "", "فشل قراءة الصورة: ${e.message}")
        } finally {
            recognizer.close()
        }
    }

    private fun fitSlope(pts: List<Pair<Double, Double>>): Float {
        if (pts.size < 2) return 0f
        val n = pts.size
        val mx = pts.sumOf { it.first } / n
        val my = pts.sumOf { it.second } / n
        val num = pts.sumOf { (it.first - mx) * (it.second - my) }
        val den = pts.sumOf { (it.first - mx) * (it.first - mx) }
        if (den == 0.0) return 0f
        return (num / den).toFloat()
    }
}
