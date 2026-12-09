package com.betterrail.data.routes

import com.betterrail.data.api.SearchTrainsResponse
import com.betterrail.data.stations.StationsRepository
import kotlinx.serialization.json.Json
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

/**
 * Verifies that [TimetableStreamParser] produces 100% identical [RouteItem]s to the legacy
 * `kotlinx.serialization` -> `RouteApi.mapTravels()` pipeline across realistic, edge-case,
 * out-of-order, and malformed payloads.
 */
class TimetableStreamParserTest {

    private val apiJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val stations = StationsRepository()
    private val isKnown: (Int) -> Boolean = stations::containsId

    private fun buildPayload(day: LocalDate, travelCount: Int, reverseKeys: Boolean = false): String {
        val rng = Random(4242 + travelCount + if (reverseKeys) 1 else 0)
        val pool = intArrayOf(3700, 3600, 4600, 3500, 3400, 3300, 3100, 2800, 2500, 2300, 2200, 999999)
        val sb = StringBuilder(travelCount * 4000)
        sb.append("{\"creationDate\":\"2026-12-13T08:00:00Z\",\"extraNested\":{\"a\":[1,2,{\"b\":\"escaped\\\"quote\\\\and\\u05ea\"}]},\"result\":{\"startFromIndex\":5,\"travels\":[")
        val start = day.atTime(5, 15)
        for (i in 0 until travelCount) {
            if (i > 0) sb.append(',')
            val dep = start.plusMinutes(i * 5L)
            val legs = if (i % 4 == 0) 2 else 1
            val legDur = 35L + rng.nextInt(0, 25)
            val arr = dep.plusMinutes(legDur * legs + if (legs == 2) 12L else 0L)
            sb.append('{')
            if (!reverseKeys) {
                sb.append("\"departureTime\":\"").append(dep).append(":00\",\"arrivalTime\":\"").append(arr).append(":00\",\"trains\":[")
            } else {
                sb.append("\"unknownObj\":{\"x\":true,\"y\":null,\"z\":-12.5e3},\"trains\":[")
            }
            var cur = dep
            for (leg in 0 until legs) {
                if (leg > 0) sb.append(',')
                val lDep = cur
                val lArr = if (leg == legs - 1) arr else lDep.plusMinutes(legDur)
                val delay = if (i % 3 == 0) rng.nextInt(0, 12) else 0
                val usePos = i % 2 == 0
                sb.append('{')
                if (reverseKeys) {
                    // Put nested arrays/objects BEFORE scalar fields to exercise arbitrary key ordering
                    sb.append("\"visaWagonData\":{\"totkr\":2,\"seatplaces\":200,\"wagons\":[{\"krsid\":5001,\"krsG3\":\"DD\",\"bicycle\":true,\"handicapped\":false,\"shurA2\":1,\"extra\":{\"nested\":[1,2,3]}}]},")
                    sb.append("\"routeStations\":[{\"stationId\":3700,\"arrivalTime\":\"06:10\",\"platform\":2,\"platformChanged\":false,\"cancelled\":false},{\"stationId\":999999,\"arrivalTime\":\"06:20\",\"platform\":1,\"platformChanged\":false,\"cancelled\":false}],")
                    sb.append("\"stopStations\":[{\"platformChanged\":true,\"cancelled\":false,\"platform\":3,\"arrivalTime\":\"").append(lDep.plusMinutes(10)).append(":00\",\"departureTime\":\"").append(lDep.plusMinutes(11)).append(":00\",\"stationId\":3500},{\"stationId\":999999,\"arrivalTime\":\"").append(lDep.plusMinutes(15)).append(":00\",\"departureTime\":\"").append(lDep.plusMinutes(16)).append(":00\",\"platform\":1}],")
                }
                sb.append("\"trainNumber\":").append(200 + i * 2 + leg)
                    .append(",\"orignStation\":3700,\"destinationStation\":2300")
                    .append(",\"originPlatform\":").append(1 + (i % 5))
                    .append(",\"destPlatform\":").append(1 + (i % 4))
                    .append(",\"departureTime\":\"").append(lDep).append(":00\"")
                    .append(",\"arrivalTime\":\"").append(lArr).append(":00\"")
                    .append(",\"isCancelled\":").append(i % 19 == 0)
                    .append(",\"originPlatformChanged\":").append(i % 11 == 0)
                    .append(",\"destPlatformChanged\":").append(i % 13 == 0)
                if (usePos) {
                    sb.append(",\"trainPosition\":{\"calcDiffMinutes\":").append(delay).append(",\"currentLastStation\":3500,\"nextStation\":3400,\"ignored\":\"abc\"}")
                } else {
                    sb.append(",\"trainPosition\":null,\"etaDiffTimes\":[{\"stationId\":3700,\"difMin\":").append(delay).append("}]")
                }
                if (!reverseKeys) {
                    sb.append(",\"stopStations\":[")
                    for (s in 0 until 4) {
                        if (s > 0) sb.append(',')
                        sb.append("{\"stationId\":").append(pool[(i + s) % pool.size])
                            .append(",\"arrivalTime\":\"").append(lDep.plusMinutes(5L * (s + 1))).append(":00\"")
                            .append(",\"departureTime\":\"").append(lDep.plusMinutes(5L * (s + 1) + 1)).append(":00\"")
                            .append(",\"platform\":").append(1 + s)
                            .append(",\"platformChanged\":").append(s == 1)
                            .append(",\"cancelled\":false}")
                    }
                    sb.append("],\"routeStations\":[")
                    for (r in 0 until 4) {
                        if (r > 0) sb.append(',')
                        sb.append("{\"stationId\":").append(pool[(i + r) % pool.size])
                            .append(",\"arrivalTime\":\"08:0").append(r).append('"')
                            .append(",\"platform\":").append(1 + r)
                            .append(",\"platformChanged\":false,\"cancelled\":false}")
                    }
                    sb.append("],\"visaWagonData\":{\"totkr\":4,\"seatplaces\":420,\"wagons\":[{\"krsid\":5001,\"shurA2\":1,\"krsG3\":\"DD\",\"handicapped\":true,\"bicycle\":false,\"extra\":\"ignored\"},{\"krsid\":5002,\"shurA2\":2,\"krsG3\":\"DD\",\"handicapped\":false,\"bicycle\":true}]}")
                }
                sb.append('}')
                cur = lArr.plusMinutes(12)
            }
            if (!reverseKeys) {
                sb.append("]}")
            } else {
                sb.append("],\"arrivalTime\":\"").append(arr).append(":00\",\"departureTime\":\"").append(dep).append(":00\"}")
            }
        }
        sb.append("]}}")
        return sb.toString()
    }

    @Test
    fun matchesLegacyJsonDecodeAndMapTravelsOn240Routes() {
        val day = LocalDate.of(2026, 12, 13)
        val raw = buildPayload(day, travelCount = 240, reverseKeys = false)
        val expected = RouteApi.mapTravels(apiJson.decodeFromString<SearchTrainsResponse>(raw).result?.travels.orEmpty(), day, isKnown)
        val actual = TimetableStreamParser.parse(Buffer().writeUtf8(raw), day, isKnownStation = isKnown)
        assertNotNull(actual)
        assertEquals(240, actual!!.size)
        assertEquals(expected, actual)
    }

    @Test
    fun matchesLegacyWithReversedKeyOrderingAndViaStation() {
        val day = LocalDate.of(2026, 12, 14)
        val raw = buildPayload(day, travelCount = 60, reverseKeys = true)
        val expected = RouteApi.mapTravels(apiJson.decodeFromString<SearchTrainsResponse>(raw).result?.travels.orEmpty(), day, viaStationId = "3500", isKnownStation = isKnown)
        val actual = TimetableStreamParser.parse(Buffer().writeUtf8(raw), day, viaStationId = "3500", isKnownStation = isKnown)
        assertNotNull(actual)
        assertEquals(60, actual!!.size)
        assertEquals(expected, actual)
        assertTrue(actual.all { it.viaStationId == "3500" })
    }

    @Test
    fun handlesNullResultEmptyTravelsAndMalformedTravelGracefully() {
        val day = LocalDate.of(2026, 12, 13)
        assertEquals(null, TimetableStreamParser.parse(Buffer().writeUtf8("""{"result":null}"""), day, isKnownStation = isKnown))
        assertEquals(null, TimetableStreamParser.parse(Buffer().writeUtf8("""{"result":{"travels":null}}"""), day, isKnownStation = isKnown))
        assertEquals(emptyList<RouteItem>(), TimetableStreamParser.parse(Buffer().writeUtf8("""{"result":{"travels":[]}}"""), day, isKnownStation = isKnown))

        val withBadTravel = """
            {"result":{"travels":[
              {"departureTime":"not-a-date","arrivalTime":"2026-12-13T09:00:00","trains":[{"trainNumber":1,"orignStation":3700,"destinationStation":2300,"departureTime":"2026-12-13T08:00:00","arrivalTime":"2026-12-13T09:00:00"}]},
              {"departureTime":"2026-12-13T08:00:00","arrivalTime":"2026-12-13T09:00:00","trains":[]},
              {"departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:30:00","trains":[{"trainNumber":42,"orignStation":3700,"destinationStation":2300,"originPlatform":2,"destPlatform":3,"departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:30:00","isCancelled":false,"originPlatformChanged":false,"destPlatformChanged":false,"stopStations":[],"routeStations":[]}]}
            ]}}
        """.trimIndent()
        val expected = RouteApi.mapTravels(apiJson.decodeFromString<SearchTrainsResponse>(withBadTravel).result?.travels.orEmpty(), day, isKnown)
        val actual = TimetableStreamParser.parse(Buffer().writeUtf8(withBadTravel), day, isKnownStation = isKnown)
        assertNotNull(actual)
        assertEquals(1, actual!!.size)
        assertEquals(expected, actual)
    }

    @Test
    fun decodesFourByteUtf8SurrogatePairsInEscapedStrings() {
        val day = LocalDate.of(2026, 12, 13)
        // Escaped backslash forces readStringAfterOpenQuote into the escaped-character UTF-8 path;
        // 🚆 (U+1F686, 4-byte UTF-8) must preserve both UTF-16 surrogates.
        val payload = """
            {"result":{"travels":[
              {"departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:30:00","trains":[
                {"trainNumber":77,"orignStation":3700,"destinationStation":2300,"originPlatform":1,"destPlatform":2,
                 "departureTime":"2026-12-13T08:30:00","arrivalTime":"2026-12-13T09:30:00",
                 "stopStations":[],"routeStations":[],
                 "visaWagonData":{"totkr":1,"seatplaces":100,"wagons":[{"krsid":1,"shurA2":1,"krsG3":"A\\🚆B","handicapped":false,"bicycle":false}]}}
              ]}
            ]}}
        """.trimIndent()
        val expected = RouteApi.mapTravels(apiJson.decodeFromString<SearchTrainsResponse>(payload).result?.travels.orEmpty(), day, isKnown)
        val actual = TimetableStreamParser.parse(Buffer().writeUtf8(payload), day, isKnownStation = isKnown)
        assertNotNull(actual)
        assertEquals("A\\🚆B", actual!![0].trains[0].carType)
        assertEquals(expected, actual)
    }
}
