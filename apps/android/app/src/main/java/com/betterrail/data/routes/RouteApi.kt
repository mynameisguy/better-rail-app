package com.betterrail.data.routes

import com.betterrail.PerfTrace
import com.betterrail.data.api.ApiTrain
import com.betterrail.data.api.ApiTravel
import com.betterrail.data.api.RailApiService
import com.betterrail.data.api.SERVER_BASE_URL
import com.betterrail.data.api.SearchTrainsRequest
import com.betterrail.data.stations.StationsRepository
import com.betterrail.data.time.IsraelTime
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Fetches a service day's routes and shapes them for the UI, as `route-api.ts` does. */
@Singleton
class RouteApi private constructor(
    private val service: RailApiService?,
    private val stations: StationsRepository,
    private val okHttp: OkHttpClient?,
    private val baseUrl: String,
) {
    @Inject constructor(
        stations: StationsRepository,
        okHttp: OkHttpClient,
    ) : this(null, stations, okHttp, SERVER_BASE_URL)

    /** Streaming constructor with a custom base URL (e.g. MockWebServer tests). */
    internal constructor(
        stations: StationsRepository,
        okHttp: OkHttpClient,
        baseUrl: String,
    ) : this(null, stations, okHttp, baseUrl)

    /** Unit-test constructor that exercises the legacy Retrofit [RailApiService] path. */
    constructor(service: RailApiService, stations: StationsRepository) : this(service, stations, null, SERVER_BASE_URL)

    suspend fun getRoutes(
        originId: String,
        destinationId: String,
        time: LocalDateTime,
        viaStationId: String? = null,
    ): List<RouteItem> {
        val (date, hour) = IsraelTime.formatForApi(time)
        val client = okHttp
        if (client != null) {
            return getRoutesStreaming(client, originId, destinationId, date, hour, time.toLocalDate(), viaStationId)
        }
        val legacy = requireNotNull(service) { "RouteApi requires either OkHttpClient or RailApiService" }
        val response = PerfTrace.async("BR:searchTrains") {
            legacy.searchTrains(
                SearchTrainsRequest(
                    fromStation = originId.toInt(),
                    toStation = destinationId.toInt(),
                    date = date,
                    hour = hour,
                    viaStation = viaStationId?.toInt(),
                ),
            )
        }
        val travels = response.result?.travels ?: error("Error fetching results")
        return PerfTrace.section("BR:mapTravels") {
            mapTravels(travels, time.toLocalDate(), viaStationId) { stations.containsId(it) }
        }
    }

    private suspend fun getRoutesStreaming(
        client: OkHttpClient,
        originId: String,
        destinationId: String,
        date: String,
        hour: String,
        requestDate: LocalDate,
        viaStationId: String?,
    ): List<RouteItem> {
        val bodyJson = buildString(180) {
            append("{\"fromStation\":").append(originId.toInt())
            append(",\"toStation\":").append(destinationId.toInt())
            append(",\"date\":\"").append(date)
            append("\",\"hour\":\"").append(hour)
            if (viaStationId != null) append("\",\"viaStation\":").append(viaStationId.toInt()).append(',')
            else append("\",")
            append("\"methodName\":\"searchTrainLuzForDateTime\",\"systemType\":\"1\",\"scheduleType\":\"ByDeparture\",\"languageId\":\"Hebrew\"}")
        }
        val request = Request.Builder()
            .url(baseUrl + TIMETABLE_PATH)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return PerfTrace.async("BR:searchTrains") {
            val response = client.newCall(request).awaitResponse()
            response.use { res ->
                if (!res.isSuccessful) error("HTTP ${res.code} fetching results")
                val body = res.body
                PerfTrace.section("BR:mapTravels") {
                    TimetableStreamParser.parse(body.source(), requestDate, viaStationId) { stations.containsId(it) }
                        ?: error("Error fetching results")
                }
            }
        }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    companion object {
        private const val TIMETABLE_PATH = "rail-api/rjpa/api/v1/timetable/searchTrainForMobile"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Maps a timetable response; `isKnownStation` drops "ghost" last stops the station list doesn't have. A travel
         * without trains or with unreadable times is skipped, not the whole day.
         */
        fun mapTravels(
            travels: List<ApiTravel>,
            requestDate: LocalDate,
            isKnownStation: (Int) -> Boolean,
        ): List<RouteItem> = mapTravels(travels, requestDate, null, isKnownStation)

        internal fun mapTravels(
            travels: List<ApiTravel>,
            requestDate: LocalDate,
            viaStationId: String?,
            isKnownStation: (Int) -> Boolean,
        ): List<RouteItem> {
            val mapped = ArrayList<RouteItem>(travels.size)
            for (i in 0 until travels.size) {
                val travel = travels[i]
                if (travel.trains.isEmpty()) continue
                val item = runCatching {
                    val dep = IsraelTime.parseIsoLocalDateTime(travel.departureTime)
                    if (!isOnServiceDay(dep, requestDate)) return@runCatching null
                    mapTravel(travel, dep, viaStationId, isKnownStation)
                }.getOrNull()
                if (item != null) mapped.add(item)
            }
            return withDurationFlags(mapped)
        }

        // The API can return the next day's departures: keep only those between midnight and 02:00
        fun isOnServiceDay(departure: LocalDateTime, requestDate: LocalDate): Boolean {
            val day = departure.toLocalDate()
            return day == requestDate || (day == requestDate.plusDays(1) && departure.hour < 2)
        }

        private fun mapTravel(
            travel: ApiTravel,
            departure: LocalDateTime,
            viaStationId: String?,
            isKnownStation: (Int) -> Boolean,
        ): RouteItem {
            val trains = travel.trains.map { mapTrain(it, isKnownStation) }
            return RouteItem(
                departureTime = departure,
                arrivalTime = IsraelTime.parseIsoLocalDateTime(travel.arrivalTime),
                trains = trains,
                delay = trains.firstOrNull()?.delay ?: 0,
                isCancelled = trains.any { it.isCancelled || it.originCancelled || it.destinationCancelled },
                viaStationId = viaStationId,
            )
        }

        private fun mapTrain(train: ApiTrain, isKnownStation: (Int) -> Boolean): Train {
            val routeStations = train.routeStations
            val scheduledLast = routeStations.lastOrNull()?.stationId
            val actualLast = train.actualLastStationId
            val lastStop = if (actualLast != null && isKnownStation(actualLast)) actualLast else scheduledLast
            var originCancelled = false
            var destCancelled = false
            var foundOrigin = false
            var foundDest = false
            val mappedRouteStations = ArrayList<RouteStation>(routeStations.size)
            for (i in 0 until routeStations.size) {
                val rs = routeStations[i]
                val cancelled = rs.cancelled ?: false
                if (!foundOrigin && rs.stationId == train.orignStation) {
                    originCancelled = cancelled
                    foundOrigin = true
                }
                if (!foundDest && rs.stationId == train.destinationStation) {
                    destCancelled = cancelled
                    foundDest = true
                }
                mappedRouteStations.add(RouteStation(rs.stationId, rs.arrivalTime, rs.platform, rs.platformChanged ?: false, cancelled))
            }
            val stops = train.stopStations
            val mappedStops = ArrayList<StopStation>(stops.size)
            for (i in 0 until stops.size) {
                val st = stops[i]
                mappedStops.add(
                    StopStation(
                        stationId = st.stationId,
                        arrivalTime = IsraelTime.parseIsoLocalDateTime(st.arrivalTime),
                        departureTime = IsraelTime.parseIsoLocalDateTime(st.departureTime),
                        platform = st.platform,
                        platformChanged = st.platformChanged ?: false,
                        cancelled = st.cancelled ?: false,
                    ),
                )
            }
            return Train(
                trainNumber = train.trainNumber,
                originStationId = train.orignStation,
                destinationStationId = train.destinationStation,
                departureTime = IsraelTime.parseIsoLocalDateTime(train.departureTime),
                arrivalTime = IsraelTime.parseIsoLocalDateTime(train.arrivalTime),
                originPlatform = train.originPlatform,
                destinationPlatform = train.destPlatform,
                stopStations = mappedStops,
                routeStations = mappedRouteStations,
                lastStopStationId = lastStop,
                isLastStopChanged = lastStop != scheduledLast,
                isCancelled = train.isCancelled ?: false,
                originCancelled = originCancelled,
                destinationCancelled = destCancelled,
                originPlatformChanged = train.originPlatformChanged ?: false,
                destinationPlatformChanged = train.destPlatformChanged ?: false,
                delay = train.trainPosition?.calcDiffMinutes ?: 0,
                position = train.trainPosition?.let { TrainPosition(it.calcDiffMinutes, it.currentLastStation, it.nextStation) },
                carType = train.visaWagonData?.wagons?.firstOrNull()?.krsG3,
                composition = train.visaWagonData?.let { data ->
                    TrainComposition(
                        wagons = data.wagons.map { Wagon(it.krsid, it.shurA2, it.handicapped, it.bicycle) },
                        cars = data.totkr,
                        seats = data.seatplaces,
                    )
                },
            )
        }
    }
}
