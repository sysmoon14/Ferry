package dev.sysmoon.ferry.parse

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** XMLTV timestamps: "20261030193000 +0000", sometimes without the offset (assume UTC). */
object XmltvTime {
    private val withOffset = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z")
    private val bare = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    fun parse(raw: String?): Long? {
        val s = raw?.trim()?.takeIf { it.length >= 14 } ?: return null
        return quick(s) ?: careful(s)
    }

    /**
     * The usual shapes, read digit by digit: a guide has two of these per listing, and the
     * formatters take twenty times as long. Null for anything unusual, which [careful] judges.
     */
    internal fun quick(s: String): Long? {
        val year = digits(s, 0, 4); val month = digits(s, 4, 2); val day = digits(s, 6, 2)
        val hour = digits(s, 8, 2); val minute = digits(s, 10, 2); val second = digits(s, 12, 2)
        if (year < 1 || month !in 1..12 || day !in 1..daysIn(year, month)) return null
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        var offset = 0
        if (s.length > 14) {
            var at = 14
            while (at < s.length && s[at] == ' ') at++
            if (s.length != at + 5 || (s[at] != '+' && s[at] != '-')) return null
            val h = digits(s, at + 1, 2); val m = digits(s, at + 3, 2)
            if (h !in 0..17 || m !in 0..59) return null
            offset = (h * 60 + m) * if (s[at] == '-') -1 else 1
        }
        return (daysSinceEpoch(year, month, day) * 86_400L + hour * 3_600 + (minute - offset) * 60 + second) * 1_000
    }

    /** The number at [from], or -1 if those characters aren't all digits. */
    private fun digits(s: String, from: Int, count: Int): Int {
        var n = 0
        for (i in from until from + count) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            n = n * 10 + d
        }
        return n
    }

    private fun daysIn(year: Int, month: Int) = when (month) {
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    /** Days from 1 January 1970, counting years from March so the leap day comes last. */
    private fun daysSinceEpoch(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        return y * 365L + y / 4 - y / 100 + y / 400 + dayOfYear - 719_468
    }

    private fun careful(s: String): Long? = runCatching {
        if (s.length > 14) {
            val normalised = s.substring(0, 14) + " " + s.substring(14).trim()
            OffsetDateTime.parse(normalised, withOffset).toInstant().toEpochMilli()
        } else {
            LocalDateTime.parse(s, bare).toInstant(ZoneOffset.UTC).toEpochMilli()
        }
    }.getOrNull()
}
