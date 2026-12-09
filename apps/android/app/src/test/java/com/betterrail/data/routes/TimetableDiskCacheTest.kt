package com.betterrail.data.routes

import com.betterrail.data.api.RailApiService
import com.betterrail.data.cache.QueryClient
import com.betterrail.data.stations.StationsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class TimetableDiskCacheTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun sampleRoutes(day: LocalDate): List<RouteItem> {
        val t1 = Train(
            trainNumber = 101,
            originStationId = 3700,
            destinationStationId = 3500,
            departureTime = day.atTime(8, 0),
            arrivalTime = day.atTime(8, 20),
            originPlatform = 2,
            destinationPlatform = 1,
            stopStations = listOf(
                StopStation(3700, day.atTime(8, 0), day.atTime(8, 1), 2, platformChanged = false, cancelled = false),
                StopStation(3500, day.atTime(8, 20), day.atTime(8, 21), 1, platformChanged = true, cancelled = false),
            ),
            routeStations = listOf(
                RouteStation(3700, "08:00", 2, platformChanged = false, cancelled = false),
                RouteStation(3500, "08:20", 1, platformChanged = true, cancelled = false),
            ),
            lastStopStationId = 2300,
            isLastStopChanged = true,
            isCancelled = false,
            originCancelled = false,
            destinationCancelled = false,
            originPlatformChanged = true,
            destinationPlatformChanged = false,
            delay = 4,
            position = TrainPosition(delayMinutes = 4, currentLastStation = 3700, nextStation = 3500),
            carType = "DD",
            composition = TrainComposition(
                wagons = listOf(Wagon(5001L, 1, accessible = true, bicycle = false), Wagon(5002L, 2, accessible = false, bicycle = true)),
                cars = 6,
                seats = 620,
            ),
        )
        val t2 = Train(
            trainNumber = 202,
            originStationId = 3500,
            destinationStationId = 2300,
            departureTime = day.atTime(8, 30),
            arrivalTime = day.atTime(9, 25),
            originPlatform = 3,
            destinationPlatform = 2,
            stopStations = listOf(StopStation(2300, day.atTime(9, 25), day.atTime(9, 26), 2, platformChanged = false, cancelled = true)),
            routeStations = listOf(RouteStation(2300, "09:25", 2, platformChanged = false, cancelled = true)),
            lastStopStationId = null,
            isLastStopChanged = false,
            isCancelled = false,
            originCancelled = false,
            destinationCancelled = false,
            originPlatformChanged = false,
            destinationPlatformChanged = true,
            delay = 0,
            position = null,
            carType = null,
            composition = null,
        )
        val r1 = RouteItem(
            departureTime = day.atTime(8, 0),
            arrivalTime = day.atTime(9, 25),
            trains = listOf(t1, t2),
            delay = 4,
            isCancelled = false,
            isMuchLonger = true,
            isMuchShorter = false,
            overtakenBy = OvertakingRoute(day.atTime(8, 15), day.atTime(9, 10), listOf(303)),
            viaStationId = "3500",
        )
        val r2 = RouteItem(
            departureTime = day.atTime(8, 15),
            arrivalTime = day.atTime(9, 10),
            trains = listOf(t1.copy(trainNumber = 303, destinationStationId = 2300, departureTime = day.atTime(8, 15), arrivalTime = day.atTime(9, 10), isCancelled = true)),
            delay = 0,
            isCancelled = true,
            isMuchLonger = false,
            isMuchShorter = true,
            overtakenBy = null,
            viaStationId = null,
        )
        return listOf(r1, r2)
    }

    @Test
    fun binaryCodecRoundTripPreservesAllFieldsExactly() {
        val day = LocalDate.of(2026, 12, 13)
        val routes = sampleRoutes(day)
        val savedAt = 1_797_150_000_000L
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { TimetableBinaryCodec.write(it, routes, savedAt) }
        val decoded = DataInputStream(ByteArrayInputStream(baos.toByteArray())).use { TimetableBinaryCodec.read(it) }
        assertNotNull(decoded)
        assertEquals(savedAt, decoded!!.savedAtMs)
        assertEquals(routes, decoded.routes)
        assertTrue(decoded.routes.all { it.durationFlagsApplied })
    }

    @Test
    fun diskCacheHandlesExpiryEvictionCorruptionAndClear() {
        val dir = tempDir.newFolder("timetable_cache")
        val cache = FileTimetableDiskCache(dir, maxEntries = 4, maxAgeMs = 10_000L)
        val day = LocalDate.of(2026, 12, 13)
        val routes = sampleRoutes(day)

        cache.write("3700", "2300", day, null, routes, savedAtMs = 1_000L)
        cache.flushForTests()
        assertEquals(routes, cache.read("3700", "2300", day, null, nowMs = 5_000L)?.routes)
        // Past maxAgeMs -> expired
        assertNull(cache.read("3700", "2300", day, null, nowMs = 20_000L))

        // Corrupt file returns null safely
        File(dir, "3700_2300_2026-12-13_direct.bin").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(cache.read("3700", "2300", day, null, nowMs = 5_000L))

        // LRU eviction keeps <= maxEntries
        for (d in 0 until 7) {
            cache.write("3700", "2300", day.plusDays(d.toLong()), null, routes, savedAtMs = 1_000L + d)
            cache.flushForTests()
            Thread.sleep(5)
        }
        val remaining = dir.listFiles { f -> f.name.endsWith(".bin") }?.size ?: 0
        assertTrue("Expected <= 4 cached files, got $remaining", remaining <= 4)

        cache.clear()
        cache.flushForTests()
        assertEquals(0, dir.listFiles { f -> f.name.endsWith(".bin") }?.size ?: 0)
    }

    @Test
    fun repositorySharesDayCacheCoalescesInFlightAndHydratesFromDiskOnRestart() {
        val day = LocalDate.of(2026, 12, 13)
        val payload = """
            {"result":{"travels":[
              {"departureTime":"2026-12-13T08:00:00","arrivalTime":"2026-12-13T08:55:00","trains":[{"trainNumber":501,"orignStation":3700,"destinationStation":2300,"originPlatform":1,"destPlatform":2,"departureTime":"2026-12-13T08:00:00","arrivalTime":"2026-12-13T08:55:00","isCancelled":false,"originPlatformChanged":false,"destPlatformChanged":false,"stopStations":[],"routeStations":[]}]},
              {"departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:25:00","trains":[{"trainNumber":502,"orignStation":3700,"destinationStation":2300,"originPlatform":1,"destPlatform":2,"departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:25:00","isCancelled":false,"originPlatformChanged":false,"destPlatformChanged":false,"stopStations":[],"routeStations":[]}]}
            ]}}
        """.trimIndent()
        val requestCount = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                Thread.sleep(60)
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(payload)
                    .build()
            }
        }
        server.start()

        val cacheDir = tempDir.newFolder("repo_disk")
        val diskCache = FileTimetableDiskCache(cacheDir)
        val stations = StationsRepository()
        val okHttp = OkHttpClient()
        val baseUrl = server.url("/api/v1/").toString()
        val apiJson = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }
        val service = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttp)
            .addConverterFactory(apiJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(RailApiService::class.java)
        val api = RouteApi(service, stations, okHttp, baseUrl)

        var nowMs = 1_797_150_000_000L
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo1 = RouteRepository(api, QueryClient(scope = scope1), diskCache) { nowMs }

            // 1. Two concurrent calls on different minutes of the same day coalesce into ONE HTTP call
            runBlocking {
                val (a, b) = listOf(
                    async(Dispatchers.IO) { repo1.prefetchSearch("3700", "2300", day.atTime(8, 0)) },
                    async(Dispatchers.IO) { repo1.prefetchSearch("3700", "2300", day.atTime(8, 4)) },
                ).awaitAll()
                assertTrue(a && b)
            }
            diskCache.flushForTests()
            assertEquals("Concurrent same-day requests should coalesce", 1, requestCount.get())

            // 2. Shifted same-day peekSearch + organizedIfReady hits RAM immediately on frame 1
            val peeked = repo1.peekSearch("3700", "2300", day.atTime(8, 9))
            assertNotNull(peeked)
            assertNotNull(repo1.organizedIfReady(listOf(peeked!!)))
            assertEquals(1, requestCount.get())

            // 3. Simulated cold process restart (fresh repo + fresh QueryClient, same disk cache):
            //    search() seeds stale-while-revalidate immediately from disk before network returns!
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                nowMs += 120_000L // 2 minutes later -> stale vs 55s fresh window, valid vs 6h disk maxAge
                val repo2 = RouteRepository(api, QueryClient(scope = scope2), diskCache) { nowMs }
                runBlocking {
                    val t0 = System.nanoTime()
                    val firstEmission = repo2.search("3700", "2300", day.atTime(8, 12), newest = true).first { it.data != null }
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                    assertEquals(2, firstEmission.data!!.routes.size)
                    // Network takes 60 ms; disk seed should deliver data far faster than 60 ms
                    assertTrue("Expected instant disk-cache seed (<50ms), took ${elapsedMs}ms", elapsedMs < 50.0)
                }

                // 4. forget() wipes both memory and disk cache
                repo2.forget()
                diskCache.flushForTests()
                assertNull(diskCache.read("3700", "2300", day, null, nowMs))
            } finally {
                scope2.cancel()
            }
        } finally {
            scope1.cancel()
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
            server.close()
        }
    }

    @Test
    fun corruptOversizedCollectionCountReturnsNullWithoutOom() {
        val dir = tempDir.newFolder("corrupt_cache")
        val cache = FileTimetableDiskCache(dir)
        val day = LocalDate.of(2026, 12, 13)
        val target = File(dir, "3700_2300_2026-12-13_direct.bin")
        DataOutputStream(target.outputStream()).use { out ->
            out.writeInt(0x42525443) // MAGIC
            out.writeInt(1) // VERSION
            out.writeLong(1_000L) // savedAtMs
            out.writeInt(1) // 1 route
            // departure + arrival DateTimes (epochDay, secondOfDay, nano)
            out.writeInt(day.toEpochDay().toInt()); out.writeInt(8 * 3600); out.writeInt(0)
            out.writeInt(day.toEpochDay().toInt()); out.writeInt(9 * 3600); out.writeInt(0)
            out.writeInt(0) // delay
            out.writeByte(0) // flags (no overtakenBy, no viaStationId)
            out.writeInt(Int.MAX_VALUE) // corrupt trainCount -> must reject without OOM
        }
        assertNull(cache.read("3700", "2300", day, null, nowMs = 2_000L))
    }
}
