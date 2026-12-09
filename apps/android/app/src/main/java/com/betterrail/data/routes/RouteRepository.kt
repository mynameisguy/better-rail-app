package com.betterrail.data.routes

import com.betterrail.PerfTrace
import com.betterrail.data.cache.QueryClient
import com.betterrail.data.cache.QueryKey
import com.betterrail.data.cache.QueryOptions
import com.betterrail.data.cache.QueryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InterruptedIOException
import java.time.LocalDate
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/** RN `routeListDayQueryKey`: ["route-search", originId, destinationId, time] — the full search with its day fallback. */
data class RouteSearchKey(val originId: String, val destinationId: String, val time: LocalDateTime) : QueryKey {
    override val queryName get() = "routeSearch"
}

/** Route details' refresh: the service day of the route's first train, optionally through a change station. */
data class RouteDayKey(val originId: String, val destinationId: String, val time: LocalDateTime, val viaStationId: String?) : QueryKey {
    override val queryName get() = "routeDay"
}

/** RN `changeStationReplacement`: the route re-planned through `viaStationId`. */
data class ChangeStationKey(val originId: String, val destinationId: String, val departure: LocalDateTime, val viaStationId: String) : QueryKey {
    override val queryName get() = "changeStation"
}

data class RouteIdentity(
    val originId: String,
    val destinationId: String,
    val departure: LocalDateTime,
    val trainNumbers: List<Int>,
    val viaStationId: String?,
)

private data class DayCacheKey(
    val originId: String,
    val destinationId: String,
    val date: LocalDate,
    val viaStationId: String?,
)

/** The timetable queries, each defined once here with the RN react-query options it mirrors. */
@Singleton
class RouteRepository internal constructor(
    private val api: RouteApi,
    private val client: QueryClient,
    private val diskCache: TimetableCacheStore?,
    private val clock: () -> Long,
) {
    @Inject constructor(
        api: RouteApi,
        client: QueryClient,
        diskCache: TimetableCacheStore,
    ) : this(api, client, diskCache, System::currentTimeMillis)

    /** Unit-test constructor without disk cache. */
    constructor(api: RouteApi, client: QueryClient) : this(api, client, null, System::currentTimeMillis)

    // Individual routes the screens have shown, so route details opens with its route (RN `initialData`)
    private val routes = object : LinkedHashMap<RouteIdentity, RouteItem>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RouteIdentity, RouteItem>) = size > 1_000
    }

    // Full-day timetables shared across different query minutes on the same service day (the API always returns the whole day)
    private val dayCache = object : LinkedHashMap<DayCacheKey, CachedDayEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DayCacheKey, CachedDayEntry>) = size > MAX_CACHED_DAYS
    }

    // Concurrent requests for the same service day (e.g. startup warmup + planner prefetch + Find tap) coalesce onto one HTTP call
    private val dayInFlight = HashMap<DayCacheKey, CompletableDeferred<List<RouteItem>>>()

    @Synchronized
    fun remember(items: List<RouteItem>) {
        for (i in 0 until items.size) {
            val item = items[i]
            routes[identity(item)] = item
        }
    }

    /** "Delete all data": the routes screens showed go with the searches and persisted disk cache. */
    @Synchronized
    fun forget() {
        generation++
        routes.clear()
        dayCache.clear()
        dayInFlight.clear()
        organizedLists.clear()
        client.clear()
        diskCache?.clear()
    }

    // A search that started before a reset doesn't put its routes back
    @Volatile private var generation = 0

    @Synchronized
    fun cached(originId: String, destinationId: String, departure: LocalDateTime, trainNumbers: List<Int>, viaStationId: String?): RouteItem? =
        routes[RouteIdentity(originId, destinationId, departure, trainNumbers, viaStationId)]

    private fun peekDayCacheInMemory(originId: String, destinationId: String, date: LocalDate, viaStationId: String?): CachedDayEntry? {
        val key = DayCacheKey(originId, destinationId, date, viaStationId)
        return synchronized(this) { dayCache[key] }
    }

    private fun readDayCacheFromDisk(originId: String, destinationId: String, date: LocalDate, viaStationId: String?): CachedDayEntry? {
        val key = DayCacheKey(originId, destinationId, date, viaStationId)
        synchronized(this) {
            dayCache[key]?.let { return it }
        }
        val started = generation
        val fromDisk = diskCache?.read(originId, destinationId, date, viaStationId, clock()) ?: return null
        synchronized(this) {
            if (generation != started) return null
            dayCache[key] = fromDisk
            remember(fromDisk.routes)
        }
        return fromDisk
    }

    /** `started`: the reset generation when the search began; nothing it brings back is kept after a later reset. */
    private suspend fun getRoutes(
        originId: String,
        destinationId: String,
        time: LocalDateTime,
        viaStationId: String?,
        started: Int = generation,
        allowFreshDayCache: Boolean = true,
    ): List<RouteItem> {
        val date = time.toLocalDate()
        val dayKey = DayCacheKey(originId, destinationId, date, viaStationId)
        while (true) {
            val existing: CompletableDeferred<List<RouteItem>>?
            val owned: CompletableDeferred<List<RouteItem>>?
            synchronized(this) {
                if (allowFreshDayCache) {
                    val now = clock()
                    val hit = dayCache[dayKey]
                    if (hit != null && now - hit.savedAtMs in 0 until DAY_FRESH_MS) {
                        return hit.routes
                    }
                    val inflight = dayInFlight[dayKey]
                    if (inflight != null) {
                        existing = inflight
                        owned = null
                    } else {
                        existing = null
                        owned = CompletableDeferred<List<RouteItem>>().also { dayInFlight[dayKey] = it }
                    }
                } else {
                    existing = null
                    owned = null
                }
            }
            if (existing != null) {
                try {
                    return existing.await()
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    // The leader that started this request was cancelled; loop and take over cleanly
                    continue
                }
            }
            try {
                val fetched = api.getRoutes(originId, destinationId, time, viaStationId)
                val now = clock()
                var shouldPersist = false
                synchronized(this) {
                    if (generation == started) {
                        remember(fetched)
                        if (fetched.isNotEmpty()) {
                            dayCache[dayKey] = CachedDayEntry(fetched, now)
                            shouldPersist = true
                        }
                    }
                    if (owned != null && dayInFlight[dayKey] === owned) dayInFlight.remove(dayKey)
                }
                if (shouldPersist) {
                    diskCache?.write(originId, destinationId, date, viaStationId, fetched, now)
                }
                owned?.complete(fetched)
                return fetched
            } catch (t: Throwable) {
                synchronized(this) {
                    if (owned != null && dayInFlight[dayKey] === owned) dayInFlight.remove(dayKey)
                }
                owned?.completeExceptionally(t)
                throw t
            }
        }
    }

    private fun searchFetcher(key: RouteSearchKey): suspend () -> RouteSearchResult = {
        // Taken before any request: a reset while this search runs leaves its answer out of every cache here
        val started = generation
        searchRoutes({ getRoutes(key.originId, key.destinationId, it, null, started, allowFreshDayCache = true) }, key.time)
            .also { prepareList(listOf(it), started) }
    }

    private val organizedLists = OrganizedLists(MAX_ORGANIZED) { PerfTrace.section("BR:organize") { organizeRouteResults(it) } }

    /** The list rows for these results, organized once per set of results (see [OrganizedLists]). Off the main thread. */
    fun organized(results: List<RouteSearchResult>): List<RouteListItem> = organizedLists[results]

    /** How many organized lists are kept (tests) */
    internal fun preparedListCount() = organizedLists.size

    /** The list rows for these results if they're already organized; never organizes (a first frame's lookup). */
    fun organizedIfReady(results: List<RouteSearchResult>): List<RouteListItem>? = organizedLists.peek(results)

    /**
     * A landed or patched search, organized ahead of the list that will show it (off the main thread). Only the list's
     * rows are prepared: route details' cache keeps what the list remembers, with the flags of the pages it shows.
     */
    private fun prepareList(results: List<RouteSearchResult>, started: Int) {
        val entry = synchronized(this) {
            if (generation != started) return
            organizedLists.entryFor(results)
        }
        entry.items
    }

    private fun seedSearchFromCache(key: RouteSearchKey, options: QueryOptions, cached: CachedDayEntry, started: Int) {
        if (cached.routes.isEmpty() || generation != started) return
        val result = routeSearchResultFor(cached.routes, key.time, key.time, dayOffset = 0)
        prepareList(listOf(result), started)
        if (generation == started) {
            client.seedIfAbsent(key, options, result, cached.savedAtMs)
        }
    }

    /** Seeds [key] synchronously from the in-memory day cache only (safe to call on the main thread). */
    private fun seedSearchFromMemory(key: RouteSearchKey, options: QueryOptions): Boolean {
        if (client.getData<RouteSearchResult>(key) != null) return true
        val started = generation
        val cached = peekDayCacheInMemory(key.originId, key.destinationId, key.time.toLocalDate(), null) ?: return false
        seedSearchFromCache(key, options, cached, started)
        return true
    }

    /** Seeds [key] from the shared day memory cache or persistent disk cache (call off the main thread). */
    private fun seedSearchFromDisk(key: RouteSearchKey, options: QueryOptions) {
        if (client.getData<RouteSearchResult>(key) != null) return
        val started = generation
        val cached = readDayCacheFromDisk(key.originId, key.destinationId, key.time.toLocalDate(), null) ?: return
        seedSearchFromCache(key, options, cached, started)
    }

    /**
     * The route list's search. The newest day refetches when stale and stays live (RN `refetchInterval: 60_000`);
     * earlier days keep what they loaded, as RN keeps them in the list's state.
     */
    fun search(originId: String, destinationId: String, time: LocalDateTime, newest: Boolean): Flow<QueryState<RouteSearchResult>> {
        val key = RouteSearchKey(originId, destinationId, time)
        val options = if (newest) {
            SEARCH_OPTIONS.copy(staleTime = DAY_FRESH_MS, refetchInterval = REFRESH_MS)
        } else {
            SEARCH_OPTIONS.copy(staleTime = Long.MAX_VALUE)
        }
        val fetcher = searchFetcher(key)
        if (seedSearchFromMemory(key, options) || diskCache == null) {
            return client.observe(key, options, fetcher)
        }
        return flow {
            withContext(Dispatchers.IO) { seedSearchFromDisk(key, options) }
            emitAll(client.observe(key, options, fetcher))
        }
    }

    /** The cached search, if any, for drawing a list's first frame without waiting for a collector. */
    fun peekSearch(originId: String, destinationId: String, time: LocalDateTime): RouteSearchResult? {
        val key = RouteSearchKey(originId, destinationId, time)
        client.getData<RouteSearchResult>(key)?.let { return it }
        // Same-day in-memory hit (e.g. startup warmup or planner prefetched 08:00, rider opened 08:04 or tapped a widget/shortcut)
        val started = generation
        val cached = peekDayCacheInMemory(originId, destinationId, time.toLocalDate(), null) ?: return null
        if (cached.routes.isEmpty() || generation != started) return null
        val result = routeSearchResultFor(cached.routes, time, time, dayOffset = 0)
        prepareList(listOf(result), started)
        if (generation == started) client.seedIfAbsent(key, SEARCH_OPTIONS, result, cached.savedAtMs)
        return result
    }

    /** Refetches this pair's searches on screen (or just the one at `time`), e.g. after an error. */
    fun retrySearch(originId: String, destinationId: String, time: LocalDateTime? = null) {
        synchronized(this) {
            val targetDate = time?.toLocalDate()
            dayCache.keys.removeAll { k ->
                k.originId == originId && k.destinationId == destinationId && (targetDate == null || k.date == targetDate)
            }
        }
        client.invalidate { it is RouteSearchKey && it.originId == originId && it.destinationId == destinationId && (time == null || it.time == time) }
    }

    /** The planner's prefetch of the same search: no retry, silent on failure (RN planner-screen.tsx). False if it failed. */
    suspend fun prefetchSearch(originId: String, destinationId: String, time: LocalDateTime): Boolean {
        val key = RouteSearchKey(originId, destinationId, time)
        return runCatching { client.fetch(key, PREFETCH_OPTIONS, searchFetcher(key)) }
            .onFailure { if (it is CancellationException) throw it }
            .isSuccess
    }

    /**
     * Cold-start warmup: hydrates the saved route's today timetable from disk cache into RAM (~1 ms) and starts a
     * background live refresh before the planner screen even finishes composing.
     */
    suspend fun warmStartupRoute(originId: String, destinationId: String, time: LocalDateTime) {
        val key = RouteSearchKey(originId, destinationId, time)
        seedSearchFromDisk(key, PREFETCH_OPTIONS)
        prefetchSearch(originId, destinationId, time)
    }

    /** Route details' live data, refreshed every minute; the fresh day is merged back into cached searches. */
    fun day(originId: String, destinationId: String, time: LocalDateTime, viaStationId: String?): Flow<QueryState<List<RouteItem>>> {
        val key = RouteDayKey(originId, destinationId, time, viaStationId)
        val options = DAY_OPTIONS
        val fetcher: suspend () -> List<RouteItem> = {
            val started = generation
            getRoutes(originId, destinationId, time, viaStationId, started, allowFreshDayCache = false).also { fresh ->
                // A change-station search isn't what the list shows (RN publishFreshRoutes)
                if (viaStationId == null && fresh.isNotEmpty()) {
                    // Only searches whose live data changed get a new result (and are organized again)
                    val patched = client.updateData<RouteSearchResult>({ it is RouteSearchKey && it.originId == originId && it.destinationId == destinationId }) {
                        val routes = patchRoutes(it.routes, fresh)
                        if (routes === it.routes) it else it.copy(routes = routes)
                    }
                    patched.forEach { prepareList(listOf(it), started) }
                }
            }
        }
        val memHit = peekDayCacheInMemory(originId, destinationId, time.toLocalDate(), viaStationId)
        if (memHit != null && memHit.routes.isNotEmpty()) {
            client.seedIfAbsent(key, options, memHit.routes, memHit.savedAtMs)
            return client.observe(key, options, fetcher)
        }
        if (client.getData<List<RouteItem>>(key) != null || diskCache == null) {
            return client.observe(key, options, fetcher)
        }
        return flow {
            withContext(Dispatchers.IO) {
                val cached = readDayCacheFromDisk(originId, destinationId, time.toLocalDate(), viaStationId)
                if (cached != null && cached.routes.isNotEmpty()) {
                    client.seedIfAbsent(key, options, cached.routes, cached.savedAtMs)
                }
            }
            emitAll(client.observe(key, options, fetcher))
        }
    }

    suspend fun routeVia(originId: String, destinationId: String, departure: LocalDateTime, viaStationId: String): RouteItem? {
        val key = ChangeStationKey(originId, destinationId, departure, viaStationId)
        return client.fetch(key, CHANGE_STATION_OPTIONS) { replacement(key) }
            // A timetable can change, so an empty replacement doesn't stick
            .also { if (it == null) client.remove(key) }
    }

    /** Warms the change-station picker, as `prefetchChangeStations`. */
    fun prefetchVia(originId: String, destinationId: String, departure: LocalDateTime, stationIds: List<String>) {
        stationIds.take(MAX_VIA_PREFETCH).forEach { id ->
            val key = ChangeStationKey(originId, destinationId, departure, id)
            client.prefetch(key, CHANGE_STATION_OPTIONS) { replacement(key).also { if (it == null) client.remove(key) } }
        }
    }

    private suspend fun replacement(key: ChangeStationKey): RouteItem? {
        val options = getRoutes(key.originId, key.destinationId, key.departure, key.viaStationId)
        return options.firstOrNull { it.departureTime == key.departure } ?: options.firstOrNull { it.departureTime > key.departure }
    }

    companion object {
        private const val REFRESH_MS = 60_000L
        /** A day fetched within 55 s is fresh across time-shifted queries and route details; the 60 s poller always fetches live. */
        private const val DAY_FRESH_MS = 55_000L
        // The planner's prefetch sets cacheTime 2 h on the shared key; the list uses react-query defaults with one retry
        private const val SEARCH_CACHE_MS = 2 * 60 * 60 * 1000L
        private val SEARCH_OPTIONS = QueryOptions(cacheTime = SEARCH_CACHE_MS, retry = ::retryOnceOnNetworkError)
        private val PREFETCH_OPTIONS = QueryOptions(cacheTime = SEARCH_CACHE_MS)
        private val DAY_OPTIONS = QueryOptions(staleTime = DAY_FRESH_MS, refetchInterval = REFRESH_MS)
        // RN replace-change-station.ts: staleTime 60 s
        private val CHANGE_STATION_OPTIONS = QueryOptions(staleTime = 60_000L)
        /** Roughly what fits on screen; each prefetch costs 2–3 rail API calls */
        private const val MAX_VIA_PREFETCH = 4
        /** A few lists' worth (the open list, its pages, the planner's prefetch) */
        private const val MAX_ORGANIZED = 8
        private const val MAX_CACHED_DAYS = 12

        /** RN `retryOnceOnNetworkError`: once more when no response came back; timeouts already waited, so they fail. */
        fun retryOnceOnNetworkError(failures: Int, error: Throwable) =
            failures < 2 && error is IOException && error !is InterruptedIOException

        /** A route is the same journey only between the same stations, leaving at the same time on the same trains. */
        fun identity(route: RouteItem) = RouteIdentity(
            route.trains.first().originStationId.toString(),
            route.trains.last().destinationStationId.toString(),
            route.departureTime,
            route.trainNumbers,
            route.viaStationId,
        )
    }
}
