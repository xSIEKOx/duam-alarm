package com.example.duamalarm

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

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
