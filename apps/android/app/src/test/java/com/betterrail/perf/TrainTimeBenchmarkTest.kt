package com.betterrail.perf

import com.betterrail.data.api.RailApiService
import com.betterrail.data.cache.QueryClient
import com.betterrail.data.routes.DateType
import com.betterrail.data.routes.RouteApi
import com.betterrail.data.routes.RouteListItem
import com.betterrail.data.routes.RouteRepository
import com.betterrail.data.routes.filterRouteData
import com.betterrail.data.routes.initialScrollIndex
import com.betterrail.data.routes.isRouteInThePast
import com.betterrail.data.routes.organizeRouteResults
import com.betterrail.data.routes.withDurationFlags
import com.betterrail.data.stations.AppLanguage
import com.betterrail.data.stations.Station
import com.betterrail.data.stations.StationSearch
import com.betterrail.data.stations.StationsRepository
import com.betterrail.data.time.DateFormatting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * End-to-end performance benchmark suite for the "time to train time" critical path and supporting hot paths.
 *
 * Run full measurements with:
 *   ./gradlew :app:testDebugUnitTest --tests com.betterrail.perf.TrainTimeBenchmarkTest \
 *     -Dbr.benchmark=true -Dbr.benchOut=build/benchmarks/baseline.json
 */
class TrainTimeBenchmarkTest {

    private val fullRun = System.getenv("BR_BENCHMARK") == "1" || java.lang.Boolean.getBoolean("br.benchmark")
    private val warmupRuns = if (fullRun) 8 else 1
    private val measureRuns = if (fullRun) 25 else 3

    private data class BenchResult(
        val name: String,
        val iterations: Int,
        val medianMs: Double,
        val p95Ms: Double,
        val minMs: Double,
        val maxMs: Double,
        val allocatedKbPerOp: Double,
        val extra: String = "",
    )

    private fun threadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            bean.getThreadAllocatedBytes(Thread.currentThread().id)
        } else {
            -1L
        }
    }

    private fun measure(name: String, extra: String = "", block: () -> Unit): BenchResult {
        repeat(warmupRuns) { block() }
        val timesMs = DoubleArray(measureRuns)
        val allocStart = threadAllocatedBytes()
        for (i in 0 until measureRuns) {
            val t0 = System.nanoTime()
            block()
            timesMs[i] = (System.nanoTime() - t0) / 1_000_000.0
        }
        val allocEnd = threadAllocatedBytes()
        val allocKb = if (allocStart >= 0 && allocEnd >= allocStart) {
            (allocEnd - allocStart) / 1024.0 / measureRuns
        } else {
            -1.0
        }
        timesMs.sort()
        val median = timesMs[timesMs.size / 2]
        val p95 = timesMs[((timesMs.size - 1) * 0.95).roundToInt()]
        return BenchResult(name, measureRuns, median, p95, timesMs.first(), timesMs.last(), allocKb, extra)
    }

    private fun gzip(bytes: ByteArray): okio.Buffer {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(bytes) }
        return okio.Buffer().write(baos.toByteArray())
    }

    /** Generates a realistic Israel Railways full-day timetable JSON matching apps/api/src/types/rail-response.ts. */
    private fun generateRealisticTimetableJson(day: LocalDate, travelCount: Int): ByteArray {
        val rng = Random(20261208 + travelCount)
        val stationPool = intArrayOf(3700, 3600, 4600, 3500, 3400, 3300, 3100, 2800, 2500, 2300, 2200, 2100, 1600, 1500, 1300, 1220, 700, 500)
        val sb = StringBuilder(travelCount * 9500)
        sb.append("{\"creationDate\":\"2026-12-08T08:00:00Z\",\"version\":\"1\",\"successStatus\":1,\"statusCode\":200,\"errorMessages\":null,\"result\":{\"startFromIndex\":12,\"travels\":[")
        val dayStart = day.atTime(5, 0)
        for (i in 0 until travelCount) {
            if (i > 0) sb.append(',')
            val dep = dayStart.plusMinutes((i * 1200L) / travelCount + rng.nextInt(0, 3))
            val legs = when {
                i % 5 == 0 -> 2
                i % 13 == 0 -> 3
                else -> 1
            }
            val legDur = if (legs == 1) 52L + rng.nextInt(0, 22) else 32L + rng.nextInt(0, 18)
            val totalDur = legDur * legs + (legs - 1) * (8L + rng.nextInt(0, 15))
            val arr = dep.plusMinutes(totalDur)
            sb.append("{\"departureTime\":\"").append(dep).append(":00")
                .append("\",\"arrivalTime\":\"").append(arr).append(":00")
                .append("\",\"freeSeats\":0,\"travelMessages\":[],\"trains\":[")
            var cursor = dep
            for (leg in 0 until legs) {
                if (leg > 0) sb.append(',')
                val lDep = cursor
                val lArr = if (leg == legs - 1) arr else lDep.plusMinutes(legDur)
                val trainNum = 100 + i * 3 + leg
                val delay = if (i % 4 == 0) rng.nextInt(1, 9) else 0
                val stopCount = 9 + rng.nextInt(0, 5)
                val routeCount = 14 + rng.nextInt(0, 5)
                sb.append("{\"trainNumber\":").append(trainNum)
                    .append(",\"orignStation\":3700,\"destinationStation\":2300")
                    .append(",\"originPlatform\":").append(1 + (i % 6))
                    .append(",\"destPlatform\":").append(1 + (i % 4))
                    .append(",\"freeSeats\":0,\"handicap\":1,\"crowded\":0")
                    .append(",\"departureTime\":\"").append(lDep).append(":00\"")
                    .append(",\"arrivalTime\":\"").append(lArr).append(":00\"")
                    .append(",\"isCancelled\":").append(i % 29 == 0)
                    .append(",\"originPlatformChanged\":").append(i % 17 == 0)
                    .append(",\"destPlatformChanged\":false")
                    .append(",\"trainPosition\":{\"calcDiffMinutes\":").append(delay)
                    .append(",\"currentLastStation\":3500,\"nextStation\":3400,\"latitude\":32.16,\"longitude\":34.81}")
                    .append(",\"etaDiffTimes\":[{\"stationId\":3700,\"difMin\":").append(delay).append("},{\"stationId\":2300,\"difMin\":").append(delay).append("}]")
                sb.append(",\"stopStations\":[")
                for (s in 0 until stopCount) {
                    if (s > 0) sb.append(',')
                    val st = lDep.plusMinutes((s * legDur) / stopCount)
                    sb.append("{\"stationId\":").append(stationPool[s % stationPool.size])
                        .append(",\"arrivalTime\":\"").append(st).append(":00\"")
                        .append(",\"departureTime\":\"").append(st.plusMinutes(1)).append(":00\"")
                        .append(",\"platform\":").append(1 + (s % 4))
                        .append(",\"crowded\":0,\"platformChanged\":false,\"cancelled\":false}")
                }
                sb.append("],\"routeStations\":[")
                for (r in 0 until routeCount) {
                    if (r > 0) sb.append(',')
                    val rt = lDep.plusMinutes((r * legDur) / routeCount)
                    val hh = rt.hour.toString().padStart(2, '0')
                    val mm = rt.minute.toString().padStart(2, '0')
                    sb.append("{\"stationId\":").append(stationPool[r % stationPool.size])
                        .append(",\"arrivalTime\":\"").append(hh).append(':').append(mm).append('"')
                        .append(",\"platform\":").append(1 + (r % 4))
                        .append(",\"crowded\":0,\"platformChanged\":false,\"cancelled\":false}")
                }
                sb.append("],\"visaWagonData\":{\"totkr\":6,\"seatplaces\":620,\"wagons\":[")
                for (w in 1..6) {
                    if (w > 1) sb.append(',')
                    sb.append("{\"krsid\":").append(5000 + w)
                        .append(",\"shurA2\":").append(w)
                        .append(",\"krsG3\":\"DD\",\"handicapped\":").append(w == 1)
                        .append(",\"bicycle\":").append(w == 6)
                        .append(",\"extra\":{\"series\":\"Bombardier\",\"capacity\":104}}")
                }
                sb.append("]}}")
                cursor = lArr.plusMinutes(10)
            }
            sb.append("]}")
        }
        sb.append("]}}")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun testStationsRepo(): StationsRepository = StationsRepository()

    private fun buildApiAndRepo(
        baseUrl: String,
        stations: StationsRepository,
        scope: CoroutineScope,
        diskCache: com.betterrail.data.routes.TimetableCacheStore? = null,
        useLegacyRetrofit: Boolean = false,
    ): Pair<OkHttpClient, RouteRepository> {
        val apiJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
            explicitNulls = false
        }
        val okHttp = OkHttpClient.Builder()
            .socketFactory(com.betterrail.di.AppModule.TcpNoDelaySocketFactory)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttp)
            .addConverterFactory(apiJson.asConverterFactory("application/json".toMediaType()))
            .build()
        val service = retrofit.create(RailApiService::class.java)
        val api = if (useLegacyRetrofit) RouteApi(service, stations) else RouteApi(service, stations, okHttp, baseUrl)
        val client = QueryClient(scope = scope)
        return okHttp to RouteRepository(api, client, diskCache, System::currentTimeMillis)
    }

    /** Matches production HTTP servers (Nginx/Cloudflare/Node) which disable Nagle so loopback tests don't stall 40 ms on Delayed-ACK. */
    private object NoDelayServerSocketFactory : javax.net.ServerSocketFactory() {
        private fun wrap(ss: java.net.ServerSocket) = object : java.net.ServerSocket() {
            override fun bind(endpoint: java.net.SocketAddress?, backlog: Int) = ss.bind(endpoint, backlog)
            override fun getLocalPort(): Int = ss.localPort
            override fun getInetAddress(): java.net.InetAddress = ss.inetAddress
            override fun getLocalSocketAddress(): java.net.SocketAddress = ss.localSocketAddress
            override fun isBound(): Boolean = ss.isBound
            override fun isClosed(): Boolean = ss.isClosed
            override fun close() = ss.close()
            override fun setSoTimeout(timeout: Int) { ss.soTimeout = timeout }
            override fun getSoTimeout(): Int = ss.soTimeout
            override fun accept(): java.net.Socket = ss.accept().apply { runCatching { tcpNoDelay = true } }
        }
        override fun createServerSocket(): java.net.ServerSocket = wrap(java.net.ServerSocket())
        override fun createServerSocket(port: Int): java.net.ServerSocket = wrap(java.net.ServerSocket(port))
        override fun createServerSocket(port: Int, backlog: Int): java.net.ServerSocket = wrap(java.net.ServerSocket(port, backlog))
        override fun createServerSocket(port: Int, backlog: Int, ifAddress: java.net.InetAddress?): java.net.ServerSocket =
            wrap(java.net.ServerSocket(port, backlog, ifAddress))
    }

    private fun renderFirstCards(data: List<RouteListItem>, now: LocalDateTime, language: AppLanguage, twelveHour: Boolean, count: Int = 12): Int {
        var rendered = 0
        var checksum = 0
        for (item in data) {
            when (item) {
                is RouteListItem.DateHeader -> checksum += DateFormatting.dayHeader(item.date, language).length
                is RouteListItem.Route -> {
                    val r = item.route
                    val dep = DateFormatting.time(r.trains.first().departureTime, twelveHour)
                    val arr = DateFormatting.time(r.trains.last().arrivalTime, twelveHour)
                    val dur = DateFormatting.duration(r.durationMinutes, language)
                    val past = isRouteInThePast(r.trains.last().arrivalTime, r.trains.last().delay, now)
                    checksum += dep.length + arr.length + dur.length + r.id.length + (if (past) 1 else 0)
                    if (++rendered >= count) break
                }
            }
        }
        return checksum
    }

    @Test
    fun runAllBenchmarks() {
        val day = LocalDate.of(2026, 12, 13) // Sunday
        val payload160 = generateRealisticTimetableJson(day, 160)
        val payload240 = generateRealisticTimetableJson(day, 240)
        val gz160 = gzip(payload160).readByteArray()
        val gz240 = gzip(payload240).readByteArray()

        var activePayload = gz160
        var networkDelayMs = 0L

        val server = MockWebServer()
        server.serverSocketFactory = NoDelayServerSocketFactory
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (networkDelayMs > 0) Thread.sleep(networkDelayMs)
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Content-Encoding", "gzip")
                    .body(okio.Buffer().write(activePayload))
                    .build()
            }
        }
        server.start()

        val results = mutableListOf<BenchResult>()
        val baseUrl = server.url("/api/v1/").toString()
        val stations = testStationsRepo()

        try {
            // 0. Isolated gzip -> JSON decode -> map -> flags -> organize -> first 12 cards (pure CPU + alloc, zero socket jitter)
            val legacyJson = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true; explicitNulls = false }
            results += measure("decode_legacy_240", "gzip -> kotlinx.serialization -> mapTravels -> flags -> organize") {
                val raw = java.util.zip.GZIPInputStream(gz240.inputStream()).readBytes().decodeToString()
                val resp = legacyJson.decodeFromString<com.betterrail.data.api.SearchTrainsResponse>(raw)
                val mapped = RouteApi.mapTravels(resp.result?.travels.orEmpty(), day) { stations.containsId(it) }
                val res = com.betterrail.data.routes.routeSearchResultFor(mapped, day.atTime(9, 0), day.atTime(9, 0))
                val org = organizeRouteResults(listOf(res))
                assertTrue(renderFirstCards(org, day.atTime(9, 0), AppLanguage.Hebrew, false) > 0)
            }
            results += measure("decode_stream_240", "gzip -> TimetableStreamParser -> flags -> organize") {
                val mapped = java.util.zip.GZIPInputStream(gz240.inputStream()).use { gis ->
                    com.betterrail.data.routes.TimetableStreamParser.parse(gis, day) { stations.containsId(it) }!!
                }
                val res = com.betterrail.data.routes.routeSearchResultFor(mapped, day.atTime(9, 0), day.atTime(9, 0))
                val org = organizeRouteResults(listOf(res))
                assertTrue(renderFirstCards(org, day.atTime(9, 0), AppLanguage.Hebrew, false) > 0)
            }

            // 1. Strictly cold-cache end-to-end: Legacy Retrofit vs Optimized Streaming (160 routes)
            activePayload = gz160
            networkDelayMs = 0L
            var minuteOffset = 0L
            run {
                val scopeLegacy = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val (httpLegacy, repoLegacy) = buildApiAndRepo(baseUrl, stations, scopeLegacy, useLegacyRetrofit = true)
                results += measure(
                    "cold_legacy_e2e_160",
                    "legacy Retrofit+kotlinx.serialization json=${payload160.size / 1024}KB",
                ) {
                    val queryTime = day.atTime(8, 0).plusMinutes(minuteOffset++ % 480)
                    repoLegacy.forget()
                    runBlocking {
                        val state = repoLegacy.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                        val all = repoLegacy.organized(listOf(state.data!!))
                        val filtered = filterRouteData(all, hideSlowTrains = true, maxChanges = null)
                        val idx = initialScrollIndex(filtered, queryTime, DateType.Departure) ?: 0
                        assertTrue(renderFirstCards(filtered.drop(idx), queryTime, AppLanguage.Hebrew, false) > 0)
                    }
                }
                scopeLegacy.cancel()
                httpLegacy.dispatcher.executorService.shutdown()
                httpLegacy.connectionPool.evictAll()
            }

            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (http1, repo1) = buildApiAndRepo(baseUrl, stations, scope1)
            results += measure(
                "cold_route_to_train_time_160",
                "json=${payload160.size / 1024}KB gz=${gz160.size / 1024}KB",
            ) {
                val queryTime = day.atTime(8, 0).plusMinutes(minuteOffset++ % 480)
                repo1.forget()
                runBlocking {
                    val state = repo1.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                    val all = repo1.organized(listOf(state.data!!))
                    val filtered = filterRouteData(all, hideSlowTrains = true, maxChanges = null)
                    val idx = initialScrollIndex(filtered, queryTime, DateType.Departure) ?: 0
                    val visible = filtered.drop(idx)
                    assertTrue(renderFirstCards(visible, queryTime, AppLanguage.Hebrew, false) > 0)
                }
            }
            scope1.cancel()
            http1.dispatcher.executorService.shutdown()
            http1.connectionPool.evictAll()

            // 2. Strictly cold-cache peak Sunday 240-route end-to-end: Legacy Retrofit vs Optimized Streaming
            activePayload = gz240
            networkDelayMs = 0L
            run {
                val scopeLegacy2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val (httpLegacy2, repoLegacy2) = buildApiAndRepo(baseUrl, stations, scopeLegacy2, useLegacyRetrofit = true)
                results += measure(
                    "cold_legacy_e2e_240",
                    "legacy Retrofit+kotlinx.serialization json=${payload240.size / 1024}KB",
                ) {
                    val queryTime = day.atTime(9, 0).plusMinutes(minuteOffset++ % 480)
                    repoLegacy2.forget()
                    runBlocking {
                        val state = repoLegacy2.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                        val all = repoLegacy2.organized(listOf(state.data!!))
                        val filtered = filterRouteData(all, hideSlowTrains = false, maxChanges = null)
                        val idx = initialScrollIndex(filtered, queryTime, DateType.Departure) ?: 0
                        assertTrue(renderFirstCards(filtered.drop(idx), queryTime, AppLanguage.Hebrew, false) > 0)
                    }
                }
                scopeLegacy2.cancel()
                httpLegacy2.dispatcher.executorService.shutdown()
                httpLegacy2.connectionPool.evictAll()
            }

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (http2, repo2) = buildApiAndRepo(baseUrl, stations, scope2)
            results += measure(
                "cold_route_to_train_time_240",
                "json=${payload240.size / 1024}KB gz=${gz240.size / 1024}KB",
            ) {
                val queryTime = day.atTime(9, 0).plusMinutes(minuteOffset++ % 480)
                repo2.forget()
                runBlocking {
                    val state = repo2.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                    val all = repo2.organized(listOf(state.data!!))
                    val filtered = filterRouteData(all, hideSlowTrains = false, maxChanges = null)
                    val idx = initialScrollIndex(filtered, queryTime, DateType.Departure) ?: 0
                    assertTrue(renderFirstCards(filtered.drop(idx), queryTime, AppLanguage.Hebrew, false) > 0)
                }
            }
            scope2.cancel()
            http2.dispatcher.executorService.shutdown()
            http2.connectionPool.evictAll()

            // 3. Same-day time-shifted query (e.g., planner prefetched 08:00, rider taps Find at 08:04 or opens RouteDetails)
            activePayload = gz160
            networkDelayMs = 80L // Realistic fast Israel cellular/API RTT
            val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (http3, repo3) = buildApiAndRepo(baseUrl, stations, scope3)
            runBlocking {
                assertTrue(repo3.prefetchSearch("3700", "2300", day.atTime(8, 0)))
            }
            var shift = 3L
            results += measure(
                "same_day_shifted_query_80ms_rtt",
                "prefetch=08:00 query=08:00+shift",
            ) {
                val queryTime = day.atTime(8, 0).plusMinutes(shift++)
                runBlocking {
                    val state = repo3.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                    val all = repo3.organized(listOf(state.data!!))
                    val idx = initialScrollIndex(all, queryTime, DateType.Departure) ?: 0
                    assertTrue(renderFirstCards(all.drop(idx), queryTime, AppLanguage.Hebrew, false) > 0)
                }
            }
            scope3.cancel()
            http3.dispatcher.executorService.shutdown()
            http3.connectionPool.evictAll()

            // 3b. Cold process reopen with binary disk cache (fresh RouteRepository + QueryClient, 80ms network RTT)
            activePayload = gz160
            networkDelayMs = 80L
            val benchCacheDir = File(System.getProperty("java.io.tmpdir"), "betterrail_bench_cache_${System.nanoTime()}").apply { mkdirs() }
            try {
                val diskCache = com.betterrail.data.routes.FileTimetableDiskCache(benchCacheDir)
                val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val (seedHttp, seedRepo) = buildApiAndRepo(baseUrl, stations, seedScope, diskCache)
                runBlocking { assertTrue(seedRepo.prefetchSearch("3700", "2300", day.atTime(8, 0))) }
                diskCache.flushForTests()
                seedScope.cancel()
                seedHttp.dispatcher.executorService.shutdown()
                seedHttp.connectionPool.evictAll()

                val reopenHttp = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
                val reopenService = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .client(reopenHttp)
                    .addConverterFactory(Json { ignoreUnknownKeys = true; coerceInputValues = true }.asConverterFactory("application/json".toMediaType()))
                    .build()
                    .create(RailApiService::class.java)
                val reopenApi = RouteApi(reopenService, stations, reopenHttp, baseUrl)
                var reopenShift = 10L
                results += measure(
                    "cold_process_reopen_80ms_rtt",
                    "fresh process -> binary disk cache -> first cards",
                ) {
                    val freshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val freshRepo = RouteRepository(reopenApi, QueryClient(scope = freshScope), diskCache, System::currentTimeMillis)
                    val queryTime = day.atTime(8, 0).plusMinutes(reopenShift++ % 300)
                    try {
                        runBlocking {
                            val state = freshRepo.search("3700", "2300", queryTime, newest = true).first { it.data != null }
                            val all = freshRepo.organized(listOf(state.data!!))
                            val idx = initialScrollIndex(all, queryTime, DateType.Departure) ?: 0
                            assertTrue(renderFirstCards(all.drop(idx), queryTime, AppLanguage.Hebrew, false) > 0)
                        }
                    } finally {
                        freshScope.cancel()
                    }
                }
                reopenHttp.dispatcher.executorService.shutdown()
                reopenHttp.connectionPool.evictAll()
            } finally {
                benchCacheDir.deleteRecursively()
            }

            // 4. Cold stations load (BR:ready.stations) — now compiled into Kotlin (zero asset IO / JSON parse)
            results += measure("stations_cold_load") {
                val repo = StationsRepository()
                assertTrue(repo.stations.isNotEmpty() && repo["3700"] != null)
            }

            // 5. Station search typing ("ח", "חי", "חיפ", "jhpv", "tel aviv", "ארלוזרוב")
            val stationList = stations.stations
            val search = StationSearch(stationList)
            val queries = listOf("ח", "חי", "חיפ", "jhpv", "tel aviv", "ארלוזרוב")
            results += measure("station_search_6_queries") {
                var hits = 0
                for (q in queries) hits += search.search(q).size
                assertTrue(hits > 0)
            }

            // 6. Isolated withDurationFlags + organizeRouteResults on 240 routes
            activePayload = gz240
            networkDelayMs = 0L
            val scope6 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (http6, repo6) = buildApiAndRepo(baseUrl, stations, scope6)
            val sample240 = runBlocking {
                repo6.search("3700", "2300", day.atTime(8, 0), newest = false).first { it.data != null }.data!!
            }
            scope6.cancel()
            http6.dispatcher.executorService.shutdown()
            http6.connectionPool.evictAll()

            results += measure("with_duration_flags_240") {
                val flagged = withDurationFlags(sample240.routes)
                assertTrue(flagged.size == sample240.routes.size)
            }
            results += measure("organize_route_results_240") {
                val organized = organizeRouteResults(listOf(sample240))
                assertTrue(organized.isNotEmpty())
            }

            // 7. RouteCard frame formatting (20 cards in Hebrew 24h + English 12h)
            val organized240 = organizeRouteResults(listOf(sample240))
            val now = day.atTime(10, 0)
            results += measure("route_card_format_20_cards") {
                val a = renderFirstCards(organized240, now, AppLanguage.Hebrew, false, 20)
                val b = renderFirstCards(organized240, now, AppLanguage.English, true, 20)
                assertTrue(a + b > 0)
            }
        } finally {
            server.close()
        }

        // Print clean markdown summary
        val sb = StringBuilder()
        sb.appendLine("\n=== BETTER RAIL ANDROID BENCHMARK RESULTS (full=$fullRun, n=$measureRuns) ===")
        sb.appendLine("| Benchmark | Median (ms) | P95 (ms) | Min (ms) | Max (ms) | Alloc (KB/op) | Notes |")
        sb.appendLine("|---|---:|---:|---:|---:|---:|---|")
        for (r in results) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "| %s | %.2f | %.2f | %.2f | %.2f | %.1f | %s |",
                    r.name, r.medianMs, r.p95Ms, r.minMs, r.maxMs, r.allocatedKbPerOp, r.extra,
                ),
            )
        }
        println(sb.toString())

        (System.getenv("BR_BENCH_OUT") ?: System.getProperty("br.benchOut"))?.takeIf { it.isNotBlank() }?.let { outPath ->
            val file = File(outPath)
            file.parentFile?.mkdirs()
            val json = buildString {
                append("{\n")
                results.forEachIndexed { idx, r ->
                    if (idx > 0) append(",\n")
                    append(
                        String.format(
                            Locale.US,
                            "  \"%s\": {\"medianMs\": %.3f, \"p95Ms\": %.3f, \"minMs\": %.3f, \"maxMs\": %.3f, \"allocKb\": %.1f}",
                            r.name, r.medianMs, r.p95Ms, r.minMs, r.maxMs, r.allocatedKbPerOp,
                        ),
                    )
                }
                append("\n}\n")
            }
            file.writeText(json)
        }
    }
}
