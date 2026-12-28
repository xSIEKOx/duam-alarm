package com.example.duamalarm

import java.time.DayOfWeek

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
