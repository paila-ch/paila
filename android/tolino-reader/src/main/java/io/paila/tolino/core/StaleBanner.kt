package io.paila.tolino.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

object StaleBanner {
    private val ARTICLE_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM. · HH:mm")
    private val ARTICLE_DATE_ONLY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.")

    fun articleDateLabel(publishedAt: String?, zone: ZoneId = ZoneId.systemDefault()): String? {
        val raw = publishedAt?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val zoned = parsePublishedZoned(raw, zone)
        if (zoned != null) return zoned.format(ARTICLE_DATE_TIME_FMT)
        return try {
            LocalDate.parse(raw).format(ARTICLE_DATE_ONLY_FMT)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePublishedZoned(raw: String, zone: ZoneId): ZonedDateTime? {
        try {
            return Instant.parse(raw).atZone(zone)
        } catch (_: Exception) {
            // Fall through
        }
        try {
            return OffsetDateTime.parse(raw).atZoneSameInstant(zone)
        } catch (_: Exception) {
            // Fall through
        }
        try {
            return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).withZoneSameInstant(zone)
        } catch (_: Exception) {
            return null
        }
    }

    fun editionBanner(editionDate: LocalDate, today: LocalDate): String? {
        if (!editionDate.isBefore(today)) return null
        val days = ChronoUnit.DAYS.between(editionDate, today)
        return if (days < 7L) {
            "Zeitung von ${germanWeekday(editionDate.dayOfWeek)}"
        } else {
            "Zeitung vom ${editionDate.dayOfMonth}. ${germanMonth(editionDate.monthValue)}"
        }
    }

    fun paperDateLabel(paperDate: LocalDate): String {
        return "${paperDate.dayOfMonth}. ${germanMonth(paperDate.monthValue)}"
    }

    fun todayHeader(today: LocalDate): String {
        return "${germanWeekday(today.dayOfWeek)}, ${today.dayOfMonth}. ${germanMonth(today.monthValue)} ${today.year}"
    }

    private fun germanWeekday(day: DayOfWeek): String = when (day) {
        DayOfWeek.MONDAY -> "Montag"
        DayOfWeek.TUESDAY -> "Dienstag"
        DayOfWeek.WEDNESDAY -> "Mittwoch"
        DayOfWeek.THURSDAY -> "Donnerstag"
        DayOfWeek.FRIDAY -> "Freitag"
        DayOfWeek.SATURDAY -> "Samstag"
        DayOfWeek.SUNDAY -> "Sonntag"
    }

    private fun germanMonth(month: Int): String = when (month) {
        1 -> "Januar"
        2 -> "Februar"
        3 -> "März"
        4 -> "April"
        5 -> "Mai"
        6 -> "Juni"
        7 -> "Juli"
        8 -> "August"
        9 -> "September"
        10 -> "Oktober"
        11 -> "November"
        12 -> "Dezember"
        else -> ""
    }
}
