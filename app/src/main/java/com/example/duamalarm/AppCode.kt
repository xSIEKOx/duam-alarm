package com.example.duamalarm

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.arabic.ArabicTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

// ---------- Model ----------
enum class Day(val dow: DayOfWeek, val label: String) {
    SATURDAY(DayOfWeek.SATURDAY, "السبت"),
    SUNDAY(DayOfWeek.SUNDAY, "الأحد"),
    MONDAY(DayOfWeek.MONDAY, "الإثنين"),
    TUESDAY(DayOfWeek.TUESDAY, "الثلاثاء"),
    WEDNESDAY(DayOfWeek.WEDNESDAY, "الأربعاء"),
    THURSDAY(DayOfWeek.THURSDAY, "الخميس"),
    FRIDAY(DayOfWeek.FRIDAY, "الجمعة")
}

enum class ShiftType(val label: String, val defaultTime: String) {
    MORNING("صباحي", "08:00"),
    EVENING("مسائي", "16:00"),
    EVENING_4("مسائي من ٤", "16:00"),
    NIGHT("ليلي", "23:00"),
    DUTY("دورية", "08:00"),
    ANNUAL("سنوية", "08:00"),
    GUARD("خفر", "08:00"),
    GUARD_SECTION("خفر قسم", "08:00"),
    UNKNOWN("غير معروف", "08:00")
}

object ShiftParser {
    fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val c: Char? = when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ى', 'ی', 'ئ' -> 'ي'
                'ة' -> 'ه'
                'ک' -> 'ك'
                'ـ' -> null
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                else -> ch
            }
            if (c != null && c !in '\u064B'..'\u065F' && c != '\u0670') sb.append(c)
        }
        return sb.toString()
    }

    fun detect(raw: String): ShiftType {
        val t = normalize(raw)
        return when {
            t.contains("صباح") -> ShiftType.MORNING
            t.contains("مساي") && (t.contains("من") || t.contains("4")) -> ShiftType.EVENING_4
            t.contains("مساي") -> ShiftType.EVENING
            t.contains("ليل") -> ShiftType.NIGHT
            t.contains("دور") -> ShiftType.DUTY
            t.contains("سنو") -> ShiftType.ANNUAL
            t.contains("خفر") && t.contains("قسم") -> ShiftType.GUARD_SECTION
            t.contains("خفر") -> ShiftType.GUARD
            else -> ShiftType.UNKNOWN
        }
    }
}

// ---------- OCR ----------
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

            val pts = dayWords.values.map { it.rect.centerX().toDouble() to it.rect.centerY().toDouble() }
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

// ---------- Alarm Store ----------
object AlarmStore {
    data class Item(val day: Day, val hour: Int, val minute: Int, val label: String)
    private const val PREFS = "alarms"
    private const val KEY = "items"

    fun save(context: Context, items: List<Item>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().apply {
                put("day", item.day.ordinal)
                put("h", item.hour)
                put("m", item.minute)
                put("label", item.label)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun load(context: Context): List<Item> {
        val s = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(s)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val day = Day.values().getOrNull(o.getInt("day")) ?: return@mapNotNull null
                Item(day, o.getInt("h"), o.getInt("m"), o.optString("label"))
            }
        } catch (e: Exception) { emptyList() }
    }
}

// ---------- Alarm Scheduler ----------
object AlarmScheduler {
    fun schedule(context: Context, day: Day, hour: Int, minute: Int): LocalDateTime {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val now = LocalDateTime.now()
        var target = now.with(TemporalAdjusters.nextOrSame(day.dow))
            .withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!target.isAfter(now)) target = target.plusWeeks(1)

        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("day", day.ordinal)
            putExtra("hour", hour)
            putExtra("minute", minute)
        }
        val pi = PendingIntent.getBroadcast(
            context, day.ordinal, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerAt = target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
        return target
    }

    fun cancelAll(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        Day.values().forEach { day ->
            val intent = Intent(context, AlarmReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context, day.ordinal, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
        }
        AlarmStore.save(context, emptyList())
    }
}

// ---------- Receivers ----------
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dayOrd = intent.getIntExtra("day", -1)
        val hour = intent.getIntExtra("hour", 8)
        val minute = intent.getIntExtra("minute", 0)
        val day = Day.values().getOrNull(dayOrd) ?: return

        showNotification(context, day, hour, minute)
        AlarmScheduler.schedule(context, day, hour, minute)
    }

    private fun showNotification(context: Context, day: Day, hour: Int, minute: Int) {
        val nm = NotificationManagerCompat.from(context)
        val channelId = "shift_alarm"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "منبهات الدوام", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(uri, attrs)
            }
            nm.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("⏰ دوام ${day.label}")
            .setContentText("الوقت الآن ${"%02d:%02d".format(hour, minute)}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .build()

        try { nm.notify(day.ordinal + 100, notification) } catch (e: SecurityException) { }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            AlarmStore.load(context).forEach {
                AlarmScheduler.schedule(context, it.day, it.hour, it.minute)
            }
        }
    }
}

// ---------- UI ----------
class MainActivity : ComponentActivity() {
    private var pendingImage by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppScreen(
                        pendingImage = pendingImage,
                        onImageConsumed = { pendingImage = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) pendingImage = uri
        }
    }
}

private fun parseTime(s: String): Pair<Int, Int>? {
    val m = Regex("^\\s*(\\d{1,2})\\s*[:.]\\s*(\\d{2})\\s*$").find(s) ?: return null
    val h = m.groupValues[1].toIntOrNull() ?: return null
    val mi = m.groupValues[2].toIntOrNull() ?: return null
    if (h !in 0..23 || mi !in 0..59) return null
    return h to mi
}

private fun two(x: Int) = if (x < 10) "0$x" else "$x"

@Composable
fun AppScreen(pendingImage: Uri?, onImageConsumed: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("times", Context.MODE_PRIVATE) }

    var nameKeyword by rememberSaveable { mutableStateOf("اياد") }
    var imageUri by remember { mutableStateOf<Uri?>(null) }
    var loading by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<OcrExtractor.ExtractResult?>(null) }
    var dayShifts by remember { mutableStateOf<Map<Day, ShiftType>>(emptyMap()) }
    var enabledDays by remember { mutableStateOf<Map<Day, Boolean>>(emptyMap()) }
    var typeTimes by remember {
        mutableStateOf(ShiftType.values().associateWith {
            prefs.getString(it.name, null) ?: it.defaultTime
        })
    }
    var message by remember { mutableStateOf<String?>(null) }
    var rerun by remember { mutableStateOf(0) }

    val pickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            imageUri = uri
            result = null; dayShifts = emptyMap(); enabledDays = emptyMap(); message = null
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(pendingImage) {
        if (pendingImage != null) { imageUri = pendingImage; onImageConsumed() }
    }

    LaunchedEffect(imageUri, rerun) {
        val uri = imageUri ?: return@LaunchedEffect
        loading = true; message = null
        try {
            val res = OcrExtractor.extract(context, uri, nameKeyword)
            result = res
            val shifts = res.dayCells.mapValues { (_, raw) -> ShiftParser.detect(raw) }
            dayShifts = shifts
            enabledDays = shifts.mapValues { (_, t) ->
                t != ShiftType.UNKNOWN && t != ShiftType.ANNUAL
            }
            if (!res.foundName) message = res.note
        } finally { loading = false }
    }

    fun doSchedule() {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            message = "فعّل «المنبهات الدقيقة» من الإعدادات التي ستفتح ثم اضغط الجدولة مجدداً."
            try {
                context.startActivity(Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:${context.packageName}")
                ))
            } catch (e: Exception) { }
            return
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) { permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }

        val items = mutableListOf<AlarmStore.Item>()
        val lines = mutableListOf<String>()

        for (day in Day.values()) {
            if (enabledDays[day] != true) continue
            val type = dayShifts[day] ?: continue
            val timeStr = typeTimes[type] ?: type.defaultTime
            val hm = parseTime(timeStr)
            if (hm == null) {
                message = "صيغة وقت غير صحيحة للنوع ${type.label}: $timeStr (استخدم HH:mm)"
                return
            }
            AlarmScheduler.schedule(context, day, hm.first, hm.second)
            items.add(AlarmStore.Item(day, hm.first, hm.second, type.label))
            lines.add("${day.label}: ${two(hm.first)}:${two(hm.second)}")
        }

        if (items.isEmpty()) { message = "لم يتم تفعيل أي يوم."; return }

        AlarmStore.save(context, items)
        message = "✅ تمت جدولة ${items.size} منبهات:\n" + lines.joinToString("\n")
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("⏰ منبهات جدول الدوام", style = MaterialTheme.typography.titleLarge)

        Text("1) اسمك كما يظهر في الجدول:", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = nameKeyword, onValueChange = { nameKeyword = it },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )

        Text("2) صورة الجدول:", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                pickLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }) { Text("اختر صورة") }
            if (imageUri != null) OutlinedButton(onClick = { rerun++ }) { Text("إعادة التحليل") }
        }
        Text("أو من واتساب: افتح الصورة ← مشاركة ← «منبه الدوام».",
            style = MaterialTheme.typography.bodySmall, color = Color.Gray)

        if (loading) Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp))
            Text("جاري قراءة الصورة...")
        }

        val res = result
        if (res != null && res.foundName) {
            Text("3) النتيجة (فعّل/أوقف كل يوم):", style = MaterialTheme.typography.labelLarge)
            for (day in Day.values()) {
                val shift = dayShifts[day]
                val rawCell = res.dayCells[day].orEmpty()
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(day.label, fontWeight = FontWeight.Bold)
                            Text(shift?.label ?: "غير موجود",
                                color = when (shift) {
                                    ShiftType.UNKNOWN, null -> MaterialTheme.colorScheme.error
                                    ShiftType.ANNUAL -> Color(0xFFB26A00)
                                    else -> MaterialTheme.colorScheme.primary
                                })
                            if (rawCell.isNotBlank()) Text("OCR: $rawCell",
                                style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                        }
                        Switch(
                            checked = enabledDays[day] == true,
                            onCheckedChange = { enabledDays = enabledDays + (day to it) }
                        )
                    }
                }
            }

            val usedTypes = dayShifts.values
                .filter { it != ShiftType.UNKNOWN && it != ShiftType.ANNUAL }.distinct()
            if (usedTypes.isNotEmpty()) {
                Text("4) وقت بداية كل نوع دوام:",
                    style = MaterialTheme.typography.labelLarge)
                for (type in usedTypes) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(type.label, Modifier.weight(1f))
                        OutlinedTextField(
                            value = typeTimes[type] ?: type.defaultTime,
                            onValueChange = { v ->
                                typeTimes = typeTimes + (type to v)
                                prefs.edit().putString(type.name, v).apply()
                            },
                            singleLine = true, modifier = Modifier.width(110.dp)
                        )
                    }
                }
            }

            Button(onClick = { doSchedule() }, modifier = Modifier.fillMaxWidth()) {
                Text("5) جدولة المنبهات الأسبوعية")
            }
            OutlinedButton(
                onClick = { AlarmScheduler.cancelAll(context); message = "تم إلغاء جميع المنبهات." },
                modifier = Modifier.fillMaxWidth()
            ) { Text("إلغاء كل المنبهات") }

        } else if (res != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Text(res.note.ifBlank { "تعذر التحليل" },
                        color = MaterialTheme.colorScheme.error)
                    if (res.rawText.isNotBlank()) Text("النص المقروء:\n${res.rawText}",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        message?.let {
            Card(Modifier.fillMaxWidth()) { Text(it, Modifier.padding(12.dp)) }
        }
    }
}
