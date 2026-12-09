package com.betterrail.data.time

import com.betterrail.data.stations.AppLanguage
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Timetable times are Israel wall-clock times; every comparison happens on Israel's clock. */
object IsraelTime {
    val zone: ZoneId = ZoneId.of("Asia/Jerusalem")
    private val rules = zone.rules

    // Cached constant-offset window (epoch seconds in UTC) for the common non-DST-transition case.
    // On 363/365 days of the year, offset lookups are a single range check with zero ZonedDateTime/Instant allocations.
    @Volatile private var cachedWindow: OffsetWindow? = null

    private class OffsetWindow(val minLocalSec: Long, val maxLocalSec: Long, val offsetSec: Int)

    fun now(): LocalDateTime = LocalDateTime.now(zone)

    /** Fast Israel epoch-second conversion; falls back to `atZone(zone)` near DST transitions. */
    fun toEpochSecond(time: LocalDateTime): Long {
        val localSec = time.toLocalDate().toEpochDay() * 86_400L + time.toLocalTime().toSecondOfDay()
        val w = cachedWindow
        if (w != null && localSec in w.minLocalSec..w.maxLocalSec) {
            return localSec - w.offsetSec
        }
        val zdt = time.atZone(zone)
        val instant = zdt.toInstant()
        // previousTransition/nextTransition are strict inequalities; +/-1 s ensures querying right on a transition
        // instant still sees that transition as the boundary rather than the transition from the previous season.
        val prev = rules.previousTransition(instant.plusSeconds(1))
        val next = rules.nextTransition(instant.minusSeconds(1))
        val offsetSec = zdt.offset.totalSeconds
        // Keep a 3-hour safety margin on each side of a DST transition so ambiguous/gap hours always hit atZone(zone)
        val margin = 3 * 3600L
        val minLocal = if (prev != null) prev.instant.epochSecond + offsetSec + margin else Long.MIN_VALUE / 2
        val maxLocal = if (next != null) next.instant.epochSecond + offsetSec - margin else Long.MAX_VALUE / 2
        if (localSec in minLocal..maxLocal) {
            cachedWindow = OffsetWindow(minLocal, maxLocal, offsetSec)
        }
        return instant.epochSecond
    }

    /** Elapsed milliseconds between two Israel wall-clock times, DST-exact without ZonedDateTime allocation on ordinary days. */
    fun betweenMillis(from: LocalDateTime, to: LocalDateTime): Long {
        val s1 = toEpochSecond(from)
        val s2 = toEpochSecond(to)
        val diffSec = s2 - s1
        val diffNano = (to.nano - from.nano).toLong()
        return diffSec * 1_000L + Math.floorDiv(diffNano, 1_000_000L)
    }

    /** Elapsed time between two Israel wall-clock times, so a DST change doesn't add or lose an hour. */
    fun between(from: LocalDateTime, to: LocalDateTime): java.time.Duration {
        val s1 = toEpochSecond(from)
        val s2 = toEpochSecond(to)
        return java.time.Duration.ofSeconds(s2 - s1, (to.nano - from.nano).toLong())
    }

    /** Fast ASCII parser for standard ISO-8601 `"YYYY-MM-DDTHH:MM:SS"` timestamps, falling back to [LocalDateTime.parse]. */
    fun parseIsoLocalDateTime(text: String): LocalDateTime {
        if (text.length == 19 && text[4] == '-' && text[7] == '-' && text[10] == 'T' && text[13] == ':' && text[16] == ':') {
            val y1 = text[0] - '0'; val y2 = text[1] - '0'; val y3 = text[2] - '0'; val y4 = text[3] - '0'
            val mo1 = text[5] - '0'; val mo2 = text[6] - '0'
            val d1 = text[8] - '0'; val d2 = text[9] - '0'
            val h1 = text[11] - '0'; val h2 = text[12] - '0'
            val mi1 = text[14] - '0'; val mi2 = text[15] - '0'
            val s1 = text[17] - '0'; val s2 = text[18] - '0'
            if ((y1 or y2 or y3 or y4 or mo1 or mo2 or d1 or d2 or h1 or h2 or mi1 or mi2 or s1 or s2) >= 0 &&
                y1 <= 9 && y2 <= 9 && y3 <= 9 && y4 <= 9 && mo1 <= 9 && mo2 <= 9 && d1 <= 9 && d2 <= 9 &&
                h1 <= 9 && h2 <= 9 && mi1 <= 9 && mi2 <= 9 && s1 <= 9 && s2 <= 9
            ) {
                return LocalDateTime.of(
                    y1 * 1000 + y2 * 100 + y3 * 10 + y4,
                    mo1 * 10 + mo2,
                    d1 * 10 + d2,
                    h1 * 10 + h2,
                    mi1 * 10 + mi2,
                    s1 * 10 + s2,
                )
            }
        }
        return LocalDateTime.parse(text)
    }

    /** The `[date, hour]` pair the timetable API takes. */
    fun formatForApi(time: LocalDateTime): Pair<String, String> =
        DateFormatting.isoDate(time.toLocalDate()) to DateFormatting.time24(time.hour, time.minute)

    /** Epoch millis of an Israel wall-clock time read in the device zone — the convention the RN stores used. */
    fun legacyMillis(time: LocalDateTime): Long = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun fromLegacyMillis(millis: Long): LocalDateTime =
        LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), ZoneId.systemDefault())
}

private val HE_LOCALE = Locale.forLanguageTag("he")
private val AR_LOCALE = Locale.forLanguageTag("ar")
private val RU_LOCALE = Locale.forLanguageTag("ru")

fun AppLanguage.locale(): Locale = when (this) {
    AppLanguage.Hebrew -> HE_LOCALE
    AppLanguage.English -> Locale.US
    AppLanguage.Arabic -> AR_LOCALE
    AppLanguage.Russian -> RU_LOCALE
}

/** Ports of the date-fns formatting the RN screens use, with the same per-locale wording. */
object DateFormatting {

    private val CLOCK_REGEX = Regex("^(\\d{1,2}):(\\d{2})$")
    private val FMT_HE_SHORT = DateTimeFormatter.ofPattern("d.M.yyyy")
    private val FMT_RU_SHORT = DateTimeFormatter.ofPattern("dd.MM.yyyy")
    private val FMT_EN_SHORT = DateTimeFormatter.ofPattern("MM/dd/yyyy")

    private val weekdayShortByLang = AppLanguage.entries.associateWith { DateTimeFormatter.ofPattern("EEE", it.locale()) }
    private val mediumDateByLang = AppLanguage.entries.associateWith { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(it.locale()) }
    private val weekdayDateByLang = AppLanguage.entries.associateWith { DateTimeFormatter.ofPattern("EEEE, dd/MM/yyyy", it.locale()) }
    private val weekdayFullByLang = AppLanguage.entries.associateWith { DateTimeFormatter.ofPattern("EEEE", it.locale()) }

    internal fun isoDate(date: LocalDate): String {
        val y = date.year
        val m = date.monthValue
        val d = date.dayOfMonth
        if (y in 0..9999) {
            return String(
                charArrayOf(
                    ('0'.code + y / 1000).toChar(),
                    ('0'.code + (y / 100) % 10).toChar(),
                    ('0'.code + (y / 10) % 10).toChar(),
                    ('0'.code + y % 10).toChar(),
                    '-',
                    ('0'.code + m / 10).toChar(),
                    ('0'.code + m % 10).toChar(),
                    '-',
                    ('0'.code + d / 10).toChar(),
                    ('0'.code + d % 10).toChar(),
                ),
            )
        }
        return date.toString()
    }

    internal fun time24(hour: Int, minute: Int): String = String(
        charArrayOf(
            ('0'.code + hour / 10).toChar(),
            ('0'.code + hour % 10).toChar(),
            ':',
            ('0'.code + minute / 10).toChar(),
            ('0'.code + minute % 10).toChar(),
        ),
    )

    private fun time12(hour: Int, minute: Int): String {
        val h12 = when (val mod = hour % 12) {
            0 -> 12
            else -> mod
        }
        val amPm = if (hour < 12) 'A' else 'P'
        val m1 = ('0'.code + minute / 10).toChar()
        val m2 = ('0'.code + minute % 10).toChar()
        return if (h12 >= 10) {
            String(charArrayOf(('0'.code + h12 / 10).toChar(), ('0'.code + h12 % 10).toChar(), ':', m1, m2, ' ', amPm, 'M'))
        } else {
            String(charArrayOf(('0'.code + h12).toChar(), ':', m1, m2, ' ', amPm, 'M'))
        }
    }

    fun time(time: LocalDateTime, use12Hour: Boolean = false): String =
        if (use12Hour) time12(time.hour, time.minute) else time24(time.hour, time.minute)

    /** A bare "HH:mm" string from the API's full-route stations, or a full ISO date-time. */
    fun clockTime(text: String, use12Hour: Boolean = false): String {
        val clock = CLOCK_REGEX.find(text)
        return if (clock != null) {
            val h = clock.groupValues[1].toInt()
            val m = clock.groupValues[2].toInt()
            if (use12Hour) time12(h, m) else time24(h, m)
        } else {
            val dt = runCatching { IsraelTime.parseIsoLocalDateTime(text) }.getOrNull() ?: return text
            time(dt, use12Hour)
        }
    }

    /** `calculateDelayedTime`: the stop time pushed by the delay, or null without a delay. */
    fun delayedClockTime(text: String, delayMinutes: Int, use12Hour: Boolean = false): String? {
        if (delayMinutes <= 0) return null
        val clock = CLOCK_REGEX.find(text)
        val base = if (clock != null) {
            LocalDateTime.of(2000, 1, 1, clock.groupValues[1].toInt(), clock.groupValues[2].toInt())
        } else {
            runCatching { IsraelTime.parseIsoLocalDateTime(text) }.getOrNull() ?: return null
        }
        return time(base.plusMinutes(delayMinutes.toLong()), use12Hour)
    }

    fun delayedTime(time: LocalDateTime, delayMinutes: Int, use12Hour: Boolean = false): String? =
        if (delayMinutes <= 0) null else time(time.plusMinutes(delayMinutes.toLong()), use12Hour)

    /** date-fns `formatDuration` of hours and minutes, joined with the locale's delimiter. */
    fun duration(totalMinutes: Long, language: AppLanguage): String {
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val minutes = totalMinutes % 60
        // Common path: under 1 day (99.99% of Israel Rail trips)
        if (days == 0L) {
            if (hours == 0L) return if (minutes > 0L) unit(minutes, Unit.Minute, language) else ""
            if (minutes == 0L) return unit(hours, Unit.Hour, language)
            val delimiter = when (language) {
                AppLanguage.Hebrew -> " ו- "
                AppLanguage.Arabic -> " و- "
                else -> " "
            }
            return unit(hours, Unit.Hour, language) + delimiter + unit(minutes, Unit.Minute, language)
        }
        val delimiter = when (language) {
            AppLanguage.Hebrew -> " ו- "
            AppLanguage.Arabic -> " و- "
            else -> " "
        }
        val sb = StringBuilder(32)
        sb.append(unit(days, Unit.Day, language))
        if (hours > 0) sb.append(delimiter).append(unit(hours, Unit.Hour, language))
        if (minutes > 0) sb.append(delimiter).append(unit(minutes, Unit.Minute, language))
        return sb.toString()
    }

    /** date-fns `formatDuration` with the default space delimiter (exchange waiting time). */
    fun plainDuration(totalMinutes: Long, language: AppLanguage): String {
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return buildList {
            if (hours > 0) add(unit(hours, Unit.Hour, language))
            if (minutes > 0) add(unit(minutes, Unit.Minute, language))
        }.joinToString(" ")
    }

    private enum class Unit { Day, Hour, Minute }

    private fun unit(count: Long, unit: Unit, language: AppLanguage): String = when (language) {
        AppLanguage.English -> {
            val word = when (unit) { Unit.Day -> "day"; Unit.Hour -> "hour"; Unit.Minute -> "minute" }
            if (count == 1L) "1 $word" else "$count ${word}s"
        }
        AppLanguage.Hebrew -> when (unit) {
            Unit.Day -> when (count) { 1L -> "יום"; 2L -> "יומיים"; else -> "$count ימים" }
            Unit.Hour -> when (count) { 1L -> "שעה"; 2L -> "שעתיים"; else -> "$count שעות" }
            Unit.Minute -> when (count) { 1L -> "דקה"; 2L -> "שתי דקות"; else -> "$count דקות" }
        }
        AppLanguage.Arabic -> {
            val forms = when (unit) {
                Unit.Day -> listOf("يوم واحد", "يومين", "%d أيام", "%d يوم")
                Unit.Hour -> listOf("ساعة واحدة", "ساعتين", "%d ساعات", "%d ساعة")
                Unit.Minute -> listOf("دقيقة واحدة", "دقيقتين", "%d دقائق", "%d دقيقة")
            }
            when {
                count == 1L -> forms[0]
                count == 2L -> forms[1]
                // Western digits, as the times beside them (the device locale may write Arabic-Indic ones)
                count in 3..10 -> forms[2].format(java.util.Locale.US, count)
                else -> forms[3].format(java.util.Locale.US, count)
            }
        }
        AppLanguage.Russian -> {
            val forms = when (unit) {
                Unit.Day -> listOf("день", "дня", "дней")
                Unit.Hour -> listOf("час", "часа", "часов")
                Unit.Minute -> listOf("минута", "минуты", "минут")
            }
            val rem10 = count % 10
            val rem100 = count % 100
            val form = when {
                rem10 == 1L && rem100 != 11L -> forms[0]
                rem10 in 2..4 && (rem100 < 10 || rem100 > 20) -> forms[1]
                else -> forms[2]
            }
            "$count $form"
        }
    }

    /** "E, PP": the abbreviated weekday and medium date, as the route list's day headers. */
    fun dayHeader(date: LocalDate, language: AppLanguage): String {
        val weekday = date.format(weekdayShortByLang.getValue(language))
        val medium = date.format(mediumDateByLang.getValue(language))
        return "$weekday, $medium"
    }

    /** "eeee, dd/MM/yyyy" as the route list warning shows dates. */
    fun weekdayDate(date: LocalDate, language: AppLanguage): String =
        date.format(weekdayDateByLang.getValue(language))

    /** date-fns `formatRelative(date, now)` in the app's locales: "today at 14:30", "Thursday at 09:00", or a date. */
    fun relative(date: LocalDateTime, now: LocalDateTime, language: AppLanguage, use12Hour: Boolean = false): String {
        val days = ChronoUnit.DAYS.between(now.toLocalDate(), date.toLocalDate())
        val p = time(date, use12Hour && language == AppLanguage.English)
        val token = when {
            days < -6 -> "other"
            days < -1 -> "lastWeek"
            days < 0 -> "yesterday"
            days < 1 -> "today"
            days < 2 -> "tomorrow"
            days < 7 -> "nextWeek"
            else -> "other"
        }
        val weekday by lazy(LazyThreadSafetyMode.NONE) { date.format(weekdayFullByLang.getValue(language)) }
        val shortDate by lazy(LazyThreadSafetyMode.NONE) {
            when (language) {
                AppLanguage.Hebrew -> date.format(FMT_HE_SHORT)
                AppLanguage.Russian -> date.format(FMT_RU_SHORT)
                else -> date.format(FMT_EN_SHORT)
            }
        }
        return when (language) {
            AppLanguage.English -> when (token) {
                "lastWeek" -> "last $weekday at $p"
                "yesterday" -> "yesterday at $p"
                "today" -> "today at $p"
                "tomorrow" -> "tomorrow at $p"
                "nextWeek" -> "$weekday at $p"
                else -> shortDate
            }
            AppLanguage.Hebrew -> when (token) {
                "lastWeek" -> "$weekday שעבר בשעה $p"
                "yesterday" -> "אתמול בשעה $p"
                "today" -> "היום בשעה $p"
                "tomorrow" -> "מחר בשעה $p"
                "nextWeek" -> "$weekday בשעה $p"
                else -> shortDate
            }
            AppLanguage.Arabic -> when (token) {
                "lastWeek" -> "أخر $weekday عند $p"
                "yesterday" -> "أمس عند $p"
                "today" -> "اليوم عند $p"
                "tomorrow" -> "غداً عند $p"
                "nextWeek" -> "$weekday عند $p"
                else -> shortDate
            }
            AppLanguage.Russian -> {
                val accusative = listOf("воскресенье", "понедельник", "вторник", "среду", "четверг", "пятницу", "субботу")
                val day = date.dayOfWeek.value % 7
                when (token) {
                    "lastWeek", "nextWeek" -> {
                        // date-fns' Russian locale starts weeks on Monday
                        val weekStart = java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)
                        val sameWeek = now.toLocalDate().with(weekStart) == date.toLocalDate().with(weekStart)
                        val prefix = when {
                            sameWeek -> if (day == 2) "во" else "в"
                            token == "lastWeek" -> when (day) { 0 -> "в прошлое"; 1, 2, 4 -> "в прошлый"; else -> "в прошлую" }
                            else -> when (day) { 0 -> "в следующее"; 1, 2, 4 -> "в следующий"; else -> "в следующую" }
                        }
                        "$prefix ${accusative[day]} в $p"
                    }
                    "yesterday" -> "вчера в $p"
                    "today" -> "сегодня в $p"
                    "tomorrow" -> "завтра в $p"
                    else -> shortDate
                }
            }
        }
    }
}
