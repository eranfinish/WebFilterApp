package com.webfilter.core.time

import com.webfilter.core.model.DailyLimit
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.Schedule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

enum class TimeState { Ok, Warn, Expired, OutsideWindow, Unlimited }

/** The time rules of one member. */
data class MemberTimeRules(val schedules: List<Schedule>, val limits: List<DailyLimit>) {
    companion object {
        fun forMember(config: FamilyConfig, memberId: String) =
            MemberTimeRules(config.schedules.filter { it.memberId == memberId }, config.dailyLimits.filter { it.memberId == memberId })
    }
}

/**
 * Extra time granted for one local date: [extraMinutes] raise that day's limit; an optional temporary window
 * [tempWindowStart, tempWindowEnd) (local minutes of day) is added.
 */
data class TimeGrant(val localDate: LocalDate, val extraMinutes: Int, val tempWindowStart: Int? = null, val tempWindowEnd: Int? = null)

/** [usedMinutes] are the credited minutes for the local date of [now] (see [UsageLedger]). */
data class TimeQuery(val rules: MemberTimeRules, val zone: ZoneId, val now: Instant, val usedMinutes: Int, val grants: List<TimeGrant>)

data class TimeStatus(
    val state: TimeState,
    val usedMinutes: Int,
    /** Today's limit including grants; null when there is none. */
    val limitMinutes: Int?,
    val remainingMinutes: Int?,
    /** End (local minutes of day) of the window containing now; null outside any window or without schedules. */
    val windowEndsAtMinute: Int?,
    val inWindow: Boolean,
) {
    val browsingAllowed: Boolean get() = state == TimeState.Ok || state == TimeState.Warn || state == TimeState.Unlimited
}

/**
 * Pure time-rule evaluation (tests/simulation/README.md section 6). Local dates, days of week and minutes of day come
 * from the family time zone, never the system's. Days of week are 0 = Sunday, as in the bundle.
 */
object TimeCalculator {
    private const val MINUTES_PER_DAY = 24 * 60
    private const val WARN_AT_REMAINING_MINUTES = 10

    fun evaluate(query: TimeQuery): TimeStatus {
        val local = query.now.atZone(query.zone)
        val today = local.toLocalDate()
        val todaysGrants = query.grants.filter { it.localDate == today }
        val day = dayIndex(local)

        val (inWindow, windowEnd) = findWindow(query.rules, day, minuteOfDay(local), todaysGrants)

        val baseLimit = todaysLimit(query.rules, day)
        val limit = if (baseLimit != null) baseLimit + todaysGrants.sumOf { it.extraMinutes } else null
        val remaining = if (limit != null) maxOf(0, limit - query.usedMinutes) else null

        val state = when {
            !inWindow -> TimeState.OutsideWindow
            limit == null -> TimeState.Unlimited
            query.usedMinutes >= limit -> TimeState.Expired
            remaining!! <= WARN_AT_REMAINING_MINUTES -> TimeState.Warn
            else -> TimeState.Ok
        }
        return TimeStatus(state, query.usedMinutes, limit, remaining, windowEnd, inWindow)
    }

    /**
     * The grant for "give N more minutes now": N extra minutes for today; if now is outside every window, or the current
     * window ends in fewer than N minutes, also a temporary window [now, now+N) for today (capped at 1440).
     */
    fun createExtension(rules: MemberTimeRules, zone: ZoneId, now: Instant, minutes: Int, existingGrants: List<TimeGrant>): TimeGrant {
        require(minutes > 0) { "minutes must be positive" }
        val local = now.atZone(zone)
        val today = local.toLocalDate()
        val minute = minuteOfDay(local)
        val (inWindow, windowEnd) = findWindow(rules, dayIndex(local), minute, existingGrants.filter { it.localDate == today })

        // Without any schedule the hours are not restricted, so a temporary window would change nothing.
        val needsWindow = rules.schedules.isNotEmpty() && (!inWindow || windowEnd!! - minute < minutes)
        return if (needsWindow) TimeGrant(today, minutes, minute, minOf(minute + minutes, MINUTES_PER_DAY)) else TimeGrant(today, minutes)
    }

    fun localDate(instant: Instant, zone: ZoneId): LocalDate = instant.atZone(zone).toLocalDate()

    fun localMinuteOfDay(instant: Instant, zone: ZoneId): Int = minuteOfDay(instant.atZone(zone))

    /** The first instant of the next local day (handles 23- and 25-hour days). */
    fun nextLocalMidnight(instant: Instant, zone: ZoneId): Instant = startOfLocalDay(localDate(instant, zone).plusDays(1), zone)

    /** The first instant of a local date: its first midnight, or the end of the gap if a transition skips it. */
    fun startOfLocalDay(date: LocalDate, zone: ZoneId): Instant = date.atStartOfDay(zone).toInstant()

    /** 0 = Sunday ... 6 = Saturday. */
    fun dayIndex(local: ZonedDateTime): Int = local.dayOfWeek.value % 7

    private fun minuteOfDay(local: ZonedDateTime) = local.hour * 60 + local.minute

    private fun todaysLimit(rules: MemberTimeRules, day: Int): Int? = rules.limits.filter { day in it.days }.minOfOrNull { it.minutes }

    /** Whether the minute is inside today's merged windows (schedules plus temporary windows), and the end of that window. */
    private fun findWindow(rules: MemberTimeRules, day: Int, minute: Int, todaysGrants: List<TimeGrant>): Pair<Boolean, Int?> {
        if (rules.schedules.isEmpty()) return true to null
        val intervals = (rules.schedules.filter { day in it.days }.map { it.startMinute to it.endMinute } +
            todaysGrants.filter { it.tempWindowStart != null && it.tempWindowEnd != null }.map { it.tempWindowStart!! to it.tempWindowEnd!! })
            .map { maxOf(0, it.first) to minOf(MINUTES_PER_DAY, it.second) }
            .filter { it.first < it.second }
            .sortedBy { it.first }
        val merged = ArrayList<Pair<Int, Int>>()
        for (interval in intervals) {
            if (merged.isNotEmpty() && interval.first <= merged.last().second)
                merged[merged.size - 1] = merged.last().first to maxOf(merged.last().second, interval.second)
            else merged.add(interval)
        }
        for ((start, end) in merged) if (start <= minute && minute < end) return true to end
        return false to null
    }
}

/**
 * Which minutes each member spent browsing (or with the screen on), per device. A minute is identified by its UTC start.
 * Marking is idempotent; several devices in the same minute count once (union by minute). A minute is credited at its
 * end: it counts at instant t only if minuteStart + 1 min <= t.
 */
class UsageLedger {
    // member -> device -> marked minutes (whole minutes since the Unix epoch)
    private val minutes = HashMap<String, HashMap<String, java.util.TreeSet<Long>>>()

    fun mark(memberId: String, deviceId: String, instant: Instant) {
        minutesOf(memberId, deviceId).add(floorMinutes(instant))
    }

    fun markMinute(memberId: String, deviceId: String, epochMinute: Long) {
        minutesOf(memberId, deviceId).add(epochMinute)
    }

    /** Distinct minutes (any device) on [localDate] that have ended by [asOf]. */
    fun creditedMinutes(memberId: String, localDate: LocalDate, zone: ZoneId, asOf: Instant): Int {
        val devices = minutes[memberId] ?: return 0
        val dayStart = ceilMinutes(TimeCalculator.startOfLocalDay(localDate, zone))
        val dayEnd = ceilMinutes(TimeCalculator.startOfLocalDay(localDate.plusDays(1), zone))
        val end = minOf(dayEnd, floorMinutes(asOf))
        if (dayStart >= end) return 0
        val credited = HashSet<Long>()
        for (set in devices.values) credited.addAll(set.subSet(dayStart, true, end - 1, true))
        return credited.size
    }

    /** All marked minute starts (epoch minutes) of a member on one device. */
    fun minutesOn(memberId: String, deviceId: String): Set<Long> = minutes[memberId]?.get(deviceId)?.toSet() ?: emptySet()

    fun entries(): List<Triple<String, String, Long>> =
        minutes.flatMap { (m, devices) -> devices.flatMap { (d, set) -> set.map { Triple(m, d, it) } } }

    fun mergeFrom(other: UsageLedger) {
        if (other === this) return
        for ((m, devices) in other.minutes) for ((d, set) in devices) minutesOf(m, d).addAll(set)
    }

    fun copy(): UsageLedger = UsageLedger().also { it.mergeFrom(this) }

    private fun minutesOf(memberId: String, deviceId: String): java.util.TreeSet<Long> =
        minutes.getOrPut(memberId) { HashMap() }.getOrPut(deviceId) { java.util.TreeSet() }

    companion object {
        fun floorMinutes(instant: Instant): Long = Math.floorDiv(instant.epochSecond, 60L)
        fun ceilMinutes(instant: Instant): Long = -Math.floorDiv(-instant.epochSecond, 60L)
    }
}
