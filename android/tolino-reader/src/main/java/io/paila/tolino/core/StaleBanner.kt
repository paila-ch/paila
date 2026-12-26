package io.paila.tolino.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

object StaleBanner {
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
