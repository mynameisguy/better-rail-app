package com.betterrail.data.routes

import androidx.compose.runtime.Immutable
import com.betterrail.data.time.IsraelTime
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Duration flags (route-duration-flags.ts)
// ---------------------------------------------------------------------------

private const val MINUTE_MS = 60_000L
private const val NANOS_PER_SECOND = 1_000_000_000L
private const val NANOS_PER_MILLI = 1_000_000L
private const val WINDOW_MS = 59 * MINUTE_MS

/**
 * Flags are relative to the routes compared against, so compute them over every route on display.
 *
 * Runs in O(N log N):
 * - `isMuchLonger` / `isMuchShorter`: sorts by first-train Israel instant and maintains 4 primitive-array monotonic
 *   deques (min/max duration for direct and exchange trains) over the symmetric 59-minute sliding window.
 * - `overtakenBy`: sweeps routes in descending departure order maintaining the best (earliest arrival, earliest
 *   departure, lowest original index) non-cancelled route per train-count bucket.
 *
 * Output is guaranteed identical to the all-pairs reference (`DurationFlagsEquivalenceTest`).
 */
fun withDurationFlags(routes: List<RouteItem>): List<RouteItem> {
    val n = routes.size
    if (n == 0) return emptyList()

    val firstSecond = LongArray(n)
    val firstNano = IntArray(n)
    val durationMs = LongArray(n)
    val exchange = BooleanArray(n)
    val depSec = LongArray(n)
    val depNano = IntArray(n)
    val arrSec = LongArray(n)
    val arrNano = IntArray(n)
    val trainCount = IntArray(n)
    val cancelled = BooleanArray(n)
    var maxTrains = 1

    for (i in 0 until n) {
        val route = routes[i]
        val firstDt = route.trains[0].departureTime
        firstSecond[i] = IsraelTime.toEpochSecond(firstDt)
        firstNano[i] = firstDt.nano
        durationMs[i] = route.durationMillis
        val tc = route.trains.size
        trainCount[i] = tc
        if (tc > maxTrains) maxTrains = tc
        exchange[i] = tc > 1
        val d = route.departureTime
        val a = route.arrivalTime
        depSec[i] = d.toLocalDate().toEpochDay() * 86_400L + d.toLocalTime().toSecondOfDay()
        depNano[i] = d.nano
        arrSec[i] = a.toLocalDate().toEpochDay() * 86_400L + a.toLocalTime().toSecondOfDay()
        arrNano[i] = a.nano
        cancelled[i] = route.isCancelled
    }

    // --- Part 1: isMuchLonger & isMuchShorter in O(N log N) via 4 flat monotonic deques ---
    val timeOrder = IntArray(n) { it }
    sortIndices(timeOrder, 0, n - 1) { a, b ->
        val c = firstSecond[a].compareTo(firstSecond[b])
        if (c != 0) c else firstNano[a].compareTo(firstNano[b])
    }

    fun withinWindow(fromIdx: Int, toIdx: Int): Boolean {
        val seconds = firstSecond[toIdx] - firstSecond[fromIdx]
        if (seconds > 3_600L || seconds < -3_600L) return false
        val ms = seconds * 1_000L + Math.floorDiv((firstNano[toIdx] - firstNano[fromIdx]).toLong(), NANOS_PER_MILLI)
        return abs(ms) <= WINDOW_MS
    }

    val minDirectQ = IntArray(n); var minDirectH = 0; var minDirectT = 0
    val minExchQ = IntArray(n); var minExchH = 0; var minExchT = 0
    val maxDirectQ = IntArray(n); var maxDirectH = 0; var maxDirectT = 0
    val maxExchQ = IntArray(n); var maxExchH = 0; var maxExchT = 0

    val longer = BooleanArray(n)
    val shorter = BooleanArray(n)

    var left = 0
    var right = 0
    for (pos in 0 until n) {
        val idx = timeOrder[pos]
        while (right < n && withinWindow(idx, timeOrder[right])) {
            val rIdx = timeOrder[right]
            val dur = durationMs[rIdx]
            if (exchange[rIdx]) {
                while (minExchT > minExchH && durationMs[timeOrder[minExchQ[minExchT - 1]]] >= dur) minExchT--
                minExchQ[minExchT++] = right
                while (maxExchT > maxExchH && durationMs[timeOrder[maxExchQ[maxExchT - 1]]] <= dur) maxExchT--
                maxExchQ[maxExchT++] = right
            } else {
                while (minDirectT > minDirectH && durationMs[timeOrder[minDirectQ[minDirectT - 1]]] >= dur) minDirectT--
                minDirectQ[minDirectT++] = right
                while (maxDirectT > maxDirectH && durationMs[timeOrder[maxDirectQ[maxDirectT - 1]]] <= dur) maxDirectT--
                maxDirectQ[maxDirectT++] = right
            }
            right++
        }
        while (left < pos && !withinWindow(idx, timeOrder[left])) left++
        while (minDirectH < minDirectT && minDirectQ[minDirectH] < left) minDirectH++
        while (minExchH < minExchT && minExchQ[minExchH] < left) minExchH++
        while (maxDirectH < maxDirectT && maxDirectQ[maxDirectH] < left) maxDirectH++
        while (maxExchH < maxExchT && maxExchQ[maxExchH] < left) maxExchH++

        val d = durationMs[idx]
        val hasMinDirect = minDirectH < minDirectT
        val hasMinExch = minExchH < minExchT
        val hasMaxDirect = maxDirectH < maxDirectT
        val hasMaxExch = maxExchH < maxExchT
        if (exchange[idx]) {
            longer[idx] = (hasMinDirect && d - durationMs[timeOrder[minDirectQ[minDirectH]]] >= 15 * MINUTE_MS) ||
                (hasMinExch && d - durationMs[timeOrder[minExchQ[minExchH]]] >= 30 * MINUTE_MS)
            shorter[idx] = (hasMaxDirect && durationMs[timeOrder[maxDirectQ[maxDirectH]]] - d >= 30 * MINUTE_MS) ||
                (hasMaxExch && durationMs[timeOrder[maxExchQ[maxExchH]]] - d >= 30 * MINUTE_MS)
        } else {
            longer[idx] = (hasMinDirect && d - durationMs[timeOrder[minDirectQ[minDirectH]]] >= 30 * MINUTE_MS) ||
                (hasMinExch && d - durationMs[timeOrder[minExchQ[minExchH]]] >= 30 * MINUTE_MS)
            shorter[idx] = (hasMaxExch && durationMs[timeOrder[maxExchQ[maxExchH]]] - d >= 15 * MINUTE_MS) ||
                (hasMaxDirect && durationMs[timeOrder[maxDirectQ[maxDirectH]]] - d >= 30 * MINUTE_MS)
        }
    }

    // --- Part 2: overtakenBy in O(N log N) via descending-departure sweep ---
    fun isBetterOvertaker(cand: Int, cur: Int): Boolean {
        if (cur < 0) return true
        val cArr = arrSec[cand].compareTo(arrSec[cur])
        if (cArr != 0) return cArr < 0
        val cArrN = arrNano[cand].compareTo(arrNano[cur])
        if (cArrN != 0) return cArrN < 0
        val cDep = depSec[cand].compareTo(depSec[cur])
        if (cDep != 0) return cDep < 0
        val cDepN = depNano[cand].compareTo(depNano[cur])
        if (cDepN != 0) return cDepN < 0
        return cand < cur
    }

    val depOrder = IntArray(n) { it }
    sortIndices(depOrder, 0, n - 1) { a, b ->
        var c = depSec[b].compareTo(depSec[a])
        if (c != 0) return@sortIndices c
        c = depNano[b].compareTo(depNano[a])
        if (c != 0) return@sortIndices c
        c = arrSec[a].compareTo(arrSec[b])
        if (c != 0) return@sortIndices c
        c = arrNano[a].compareTo(arrNano[b])
        if (c != 0) return@sortIndices c
        a.compareTo(b)
    }

    val bestLater = IntArray(maxTrains + 1) { -1 }
    val bestSameDep = IntArray(maxTrains + 1) { -1 }
    val overtakenByIdx = IntArray(n) { -1 }

    var gStart = 0
    while (gStart < n) {
        val gDepS = depSec[depOrder[gStart]]
        val gDepN = depNano[depOrder[gStart]]
        var gEnd = gStart + 1
        while (gEnd < n && depSec[depOrder[gEnd]] == gDepS && depNano[depOrder[gEnd]] == gDepN) gEnd++

        bestSameDep.fill(-1)
        var sStart = gStart
        while (sStart < gEnd) {
            val sArrS = arrSec[depOrder[sStart]]
            val sArrN = arrNano[depOrder[sStart]]
            var sEnd = sStart + 1
            while (sEnd < gEnd && arrSec[depOrder[sEnd]] == sArrS && arrNano[depOrder[sEnd]] == sArrN) sEnd++

            // Evaluate every route in this (dep, arr) sub-group against later departures (arr <= sArr) and earlier-arriving same-departure routes (arr < sArr)
            for (p in sStart until sEnd) {
                val i = depOrder[p]
                val tc = trainCount[i]
                var best = -1
                val candLater = bestLater[tc]
                if (candLater >= 0) {
                    val cArr = arrSec[candLater].compareTo(sArrS)
                    if (cArr < 0 || (cArr == 0 && arrNano[candLater] <= sArrN)) {
                        best = candLater
                    }
                }
                val candSame = bestSameDep[tc]
                if (candSame >= 0 && isBetterOvertaker(candSame, best)) {
                    best = candSame
                }
                overtakenByIdx[i] = best
            }

            // Fold non-cancelled routes of this sub-group into bestSameDep for strictly-later arrivals in the same departure group
            for (p in sStart until sEnd) {
                val j = depOrder[p]
                if (!cancelled[j]) {
                    for (k in trainCount[j]..maxTrains) {
                        if (isBetterOvertaker(j, bestSameDep[k])) bestSameDep[k] = j
                    }
                }
            }
            sStart = sEnd
        }

        // Fold this departure group into bestLater for all earlier departures
        for (k in 1..maxTrains) {
            val cand = bestSameDep[k]
            if (cand >= 0 && isBetterOvertaker(cand, bestLater[k])) {
                bestLater[k] = cand
            }
        }
        gStart = gEnd
    }

    return List(n) { i ->
        val src = routes[i]
        val best = overtakenByIdx[i]
        val overtaken = if (best >= 0) {
            val o = routes[best]
            OvertakingRoute(o.departureTime, o.arrivalTime, o.trainNumbers)
        } else {
            null
        }
        val out = if (src.isMuchLonger == longer[i] && src.isMuchShorter == shorter[i] && src.overtakenBy == overtaken) {
            src
        } else {
            src.copy(isMuchLonger = longer[i], isMuchShorter = shorter[i], overtakenBy = overtaken)
        }
        out.durationFlagsApplied = true
        out
    }
}

/** Allocation-free primitive IntArray introsort/quicksort with insertion sort cutoff. */
private inline fun sortIndices(a: IntArray, lo: Int, hi: Int, compare: (Int, Int) -> Int) {
    if (lo >= hi) return
    val stack = IntArray(64)
    var top = 0
    stack[top++] = lo
    stack[top++] = hi
    while (top > 0) {
        val right = stack[--top]
        val left = stack[--top]
        if (right - left <= 16) {
            for (i in left + 1..right) {
                val v = a[i]
                var j = i - 1
                while (j >= left && compare(a[j], v) > 0) {
                    a[j + 1] = a[j]
                    j--
                }
                a[j + 1] = v
            }
            continue
        }
        // Median-of-three pivot
        val mid = (left + right) ushr 1
        if (compare(a[mid], a[left]) < 0) { val t = a[left]; a[left] = a[mid]; a[mid] = t }
        if (compare(a[right], a[left]) < 0) { val t = a[left]; a[left] = a[right]; a[right] = t }
        if (compare(a[right], a[mid]) < 0) { val t = a[mid]; a[mid] = a[right]; a[right] = t }
        val pivot = a[mid]
        var i = left
        var j = right
        while (i <= j) {
            while (compare(a[i], pivot) < 0) i++
            while (compare(a[j], pivot) > 0) j--
            if (i <= j) {
                val t = a[i]; a[i] = a[j]; a[j] = t
                i++; j--
            }
        }
        // Push larger partition first so stack depth is O(log N)
        val leftSize = j - left
        val rightSize = right - i
        if (leftSize > rightSize) {
            if (left < j) { stack[top++] = left; stack[top++] = j }
            if (i < right) { stack[top++] = i; stack[top++] = right }
        } else {
            if (i < right) { stack[top++] = i; stack[top++] = right }
            if (left < j) { stack[top++] = left; stack[top++] = j }
        }
    }
}

/** A later train that gets there sooner, with no more changes: waiting for it beats taking this one. */
fun findOvertakingRoute(route: RouteItem, others: List<RouteItem>): OvertakingRoute? {
    var best: RouteItem? = null
    for (other in others) {
        val overtakes = other !== route &&
            !other.isCancelled &&
            other.trains.size <= route.trains.size &&
            other.departureTime >= route.departureTime &&
            other.arrivalTime <= route.arrivalTime &&
            (other.departureTime > route.departureTime || other.arrivalTime < route.arrivalTime)
        val current = best
        if (overtakes && (current == null || other.arrivalTime < current.arrivalTime ||
                (other.arrivalTime == current.arrivalTime && other.departureTime < current.departureTime))
        ) {
            best = other
        }
    }
    return best?.let { OvertakingRoute(it.departureTime, it.arrivalTime, it.trainNumbers) }
}

// ---------------------------------------------------------------------------
// Search (search-routes.ts)
// ---------------------------------------------------------------------------

/** An empty timetable is an expected outcome; request failures must remain errors. */
class RoutesNotFoundException : Exception("Not found")

/** Looks up to three days ahead when the requested day has no trains. */
suspend fun searchRoutes(
    getRoutes: suspend (LocalDateTime) -> List<RouteItem>,
    requestedTime: LocalDateTime,
): RouteSearchResult {
    for (dayOffset in 0 until 4) {
        val resolvedTime = requestedTime.plusDays(dayOffset.toLong())
        val routes = getRoutes(resolvedTime)
        if (routes.isEmpty()) continue
        return routeSearchResultFor(routes, requestedTime, resolvedTime, dayOffset)
    }
    throw RoutesNotFoundException()
}

/** Builds a [RouteSearchResult] from a day's routes for a specific [requestedTime]. */
internal fun routeSearchResultFor(
    routes: List<RouteItem>,
    requestedTime: LocalDateTime,
    resolvedTime: LocalDateTime,
    dayOffset: Int = 0,
): RouteSearchResult {
    val resultType = when {
        dayOffset > 0 -> ResultType.DifferentDate
        else -> {
            var minAbsMs = Long.MAX_VALUE
            for (i in 0 until routes.size) {
                val diff = abs(IsraelTime.betweenMillis(requestedTime, routes[i].departureTime))
                if (diff < minAbsMs) minAbsMs = diff
            }
            if (minAbsMs != Long.MAX_VALUE && minAbsMs / MINUTE_MS >= 90L) {
                ResultType.DifferentHour
            } else {
                ResultType.Normal
            }
        }
    }
    return RouteSearchResult(routes, requestedTime, resolvedTime, resultType)
}

// ---------------------------------------------------------------------------
// Route list data (route-list-query.ts, settings.ts)
// ---------------------------------------------------------------------------

@Immutable
sealed interface RouteListItem {
    @Immutable data class DateHeader(val date: LocalDate) : RouteListItem
    @Immutable data class Route(val route: RouteItem) : RouteListItem
}

fun upsertRouteResult(results: List<RouteSearchResult>, result: RouteSearchResult): List<RouteSearchResult> =
    (results.filter { it.requestedTime != result.requestedTime } + result).sortedBy { it.requestedTime }

fun organizeRouteResults(results: List<RouteSearchResult>): List<RouteListItem> {
    if (results.isEmpty()) return emptyList()

    val routes: List<RouteItem> = if (results.size == 1) {
        val single = results[0].routes
        if (single.isEmpty()) return emptyList()
        var allFlagged = true
        var uniqueIds = true
        val seenIds = HashSet<String>(single.size * 2)
        for (i in 0 until single.size) {
            val r = single[i]
            if (!r.durationFlagsApplied) allFlagged = false
            if (!seenIds.add(r.id)) uniqueIds = false
        }
        val base = if (allFlagged && uniqueIds) {
            single
        } else {
            val deduped = if (uniqueIds) single else {
                val byId = LinkedHashMap<String, RouteItem>(single.size * 2)
                for (i in 0 until single.size) { val r = single[i]; byId[r.id] = r }
                byId.values.toList()
            }
            withDurationFlags(deduped)
        }
        // Most API responses are already sorted by departureTime; check in O(N) before allocating a sorted copy
        var sorted = true
        for (i in 1 until base.size) {
            if (base[i].departureTime < base[i - 1].departureTime) {
                sorted = false
                break
            }
        }
        if (sorted) base else base.sortedBy { it.departureTime }
    } else {
        // Adjacent service days can both include the same after-midnight departure
        val totalSize = results.sumOf { it.routes.size }
        val byId = LinkedHashMap<String, RouteItem>(totalSize * 2)
        for (res in results) {
            for (r in res.routes) byId[r.id] = r
        }
        // Each day's flags only saw that day's routes; after-midnight trains need the evening before too
        withDurationFlags(byId.values.toList()).sortedBy { it.departureTime }
    }

    val data = ArrayList<RouteListItem>(routes.size + 4)
    var previous: LocalDate? = null
    for (i in 0 until routes.size) {
        val route = routes[i]
        val date = route.trains[0].departureTime.toLocalDate()
        if (date != previous) data.add(RouteListItem.DateHeader(date))
        data.add(RouteListItem.Route(route))
        previous = date
    }
    return data
}

/**
 * [organizeRouteResults] memoised by the identity of the results: a list's first frame, each of its collectors and its
 * fetch-status changes reuse one computation, and a fetch can compute it ahead of the list. Results are immutable, so
 * the same objects always organize the same way; a refetch or a live patch brings new objects and a new computation.
 * Concurrent requests for the same results share one computation.
 */
class OrganizedLists(
    private val capacity: Int,
    private val organize: (List<RouteSearchResult>) -> List<RouteListItem> = ::organizeRouteResults,
) {
    class Entry internal constructor(val key: List<RouteSearchResult>, compute: () -> List<RouteListItem>) {
        private val lazyItems = lazy(compute)
        val items: List<RouteListItem> get() = lazyItems.value
        val isComputed: Boolean get() = lazyItems.isInitialized()
    }

    // Least recently used first
    private val entries = ArrayDeque<Entry>()

    // Called holding the lock; a hit becomes the most recently used
    private fun find(results: List<RouteSearchResult>): Entry? {
        val index = entries.indexOfFirst { e -> e.key.size == results.size && e.key.indices.all { e.key[it] === results[it] } }
        if (index < 0) return null
        return entries.removeAt(index).also { entries.addLast(it) }
    }

    /** The rows if already organized; never computes (for the main thread). */
    fun peek(results: List<RouteSearchResult>): List<RouteListItem>? = synchronized(entries) { find(results)?.takeIf { it.isComputed }?.items }

    /** The entry for these results, added (not yet computed) if missing. */
    fun entryFor(results: List<RouteSearchResult>): Entry = synchronized(entries) {
        find(results) ?: Entry(results.toList()) { organize(results) }.also {
            entries.addLast(it)
            while (entries.size > capacity) entries.removeFirst()
        }
    }

    operator fun get(results: List<RouteSearchResult>): List<RouteListItem> = entryFor(results).items

    fun clear() = synchronized(entries) { entries.clear() }

    val size: Int get() = synchronized(entries) { entries.size }
}

/** Drops routes the filters hide and date headers left empty. Slow trains include ones a later train beats. */
fun filterRouteData(data: List<RouteListItem>, hideSlowTrains: Boolean, maxChanges: Int?): List<RouteListItem> {
    if (!hideSlowTrains && maxChanges == null) return data
    val result = ArrayList<RouteListItem>(data.size)
    var pendingHeader: RouteListItem.DateHeader? = null
    for (i in 0 until data.size) {
        when (val item = data[i]) {
            is RouteListItem.DateHeader -> pendingHeader = item
            is RouteListItem.Route -> {
                val route = item.route
                val slow = hideSlowTrains && (route.isMuchLonger || route.overtakenBy != null)
                val tooManyChanges = maxChanges != null && route.trains.size - 1 > maxChanges
                if (!slow && !tooManyChanges) {
                    pendingHeader?.let { result.add(it) }
                    pendingHeader = null
                    result.add(item)
                }
            }
        }
    }
    return result
}

/** The row to open the list on: the train closest to the requested time, or its date header when it's the day's first. */
fun initialScrollIndex(data: List<RouteListItem>, time: LocalDateTime, dateType: DateType): Int? {
    var bestIndex = -1
    var bestDiff = Long.MAX_VALUE
    val byDeparture = dateType == DateType.Departure
    for (i in 0 until data.size) {
        val item = data[i] as? RouteListItem.Route ?: continue
        val trains = item.route.trains
        val t = if (byDeparture) trains[0].departureTime else trains[trains.size - 1].arrivalTime
        val diff = abs(IsraelTime.betweenMillis(time, t))
        if (diff < bestDiff) {
            bestDiff = diff
            bestIndex = i
        }
    }
    if (bestIndex < 0) return null
    // The first train of a later day must never hide the date that tells it apart from today
    return if (bestIndex > 0 && data[bestIndex - 1] is RouteListItem.DateHeader) bestIndex - 1 else bestIndex
}

@Immutable
data class RouteListWarning(val requestedTime: LocalDateTime, val routesDate: LocalDateTime, val type: ResultType)

fun routeListWarning(results: List<RouteSearchResult>): RouteListWarning? {
    val result = results.firstOrNull { it.resultType != ResultType.Normal && it.routes.isNotEmpty() } ?: return null
    return RouteListWarning(result.requestedTime, result.routes[0].trains[0].departureTime, result.resultType)
}

/**
 * Merges fresh live data (delays, platforms, cancellations) into matching routes, keeping list-relative flags. Routes
 * whose live data is unchanged stay the same objects, and with nothing changed the same list comes back.
 */
fun patchRoutes(routes: List<RouteItem>, fresh: List<RouteItem>): List<RouteItem> {
    val byId = fresh.associateBy { it.id }
    var changed = false
    val patched = routes.map { route ->
        val live = byId[route.id] ?: return@map route
        if (live.delay == route.delay && live.isCancelled == route.isCancelled && live.trains == route.trains) return@map route
        changed = true
        route.copy(delay = live.delay, isCancelled = live.isCancelled, trains = live.trains)
    }
    return if (changed) patched else routes
}

/** The route leaving at `departure` on these trains, used to refresh route details; train numbers repeat daily. */
fun findSelectedRoute(routes: List<RouteItem>, departure: LocalDateTime, trainNumbers: List<Int>): RouteItem? =
    routes.firstOrNull { it.departureTime == departure && it.trainNumbers == trainNumbers }

/**
 * Merges a refresh into the route on screen: live data from `fresh`, the list's flags kept, and the
 * "better to wait" recommendation re-checked against the refreshed day so a cancelled or slower target drops out.
 */
fun refreshRoute(current: RouteItem?, fresh: RouteItem?, day: List<RouteItem>): RouteItem? {
    if (fresh == null) return current
    val merged = if (current != null) current.copy(delay = fresh.delay, isCancelled = fresh.isCancelled, trains = fresh.trains) else fresh
    return if (merged.overtakenBy != null || fresh.overtakenBy != null) merged.copy(overtakenBy = findOvertakingRoute(merged, day)) else merged
}

fun isRouteInThePast(arrivalTime: LocalDateTime, delay: Int, now: LocalDateTime): Boolean =
    now.isAfter(arrivalTime.plusMinutes(delay.toLong()))
