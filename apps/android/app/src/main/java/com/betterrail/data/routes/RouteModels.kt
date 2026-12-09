package com.betterrail.data.routes

import androidx.compose.runtime.Immutable
import com.betterrail.data.time.IsraelTime
import java.time.LocalDateTime

@Immutable
data class TrainPosition(
    val delayMinutes: Int,
    /** The last station the train reached, when there's a live position */
    val currentLastStation: Int?,
    /** 0 while the train stands at currentLastStation; otherwise the station it's heading to */
    val nextStation: Int?,
)

@Immutable
data class StopStation(
    val stationId: Int,
    val arrivalTime: LocalDateTime,
    val departureTime: LocalDateTime,
    val platform: Int,
    val platformChanged: Boolean,
    val cancelled: Boolean,
)

/** A station on the train's whole run; the API sends a bare "HH:mm" time here. */
@Immutable
data class RouteStation(
    val stationId: Int,
    val arrivalTime: String,
    val platform: Int,
    val platformChanged: Boolean,
    val cancelled: Boolean,
)

@Immutable
data class Train(
    val trainNumber: Int,
    val originStationId: Int,
    val destinationStationId: Int,
    val departureTime: LocalDateTime,
    val arrivalTime: LocalDateTime,
    val originPlatform: Int,
    val destinationPlatform: Int,
    val stopStations: List<StopStation>,
    val routeStations: List<RouteStation>,
    /** The train's last stop, live when the realtime feed changed it */
    val lastStopStationId: Int?,
    val isLastStopChanged: Boolean,
    val isCancelled: Boolean,
    /** The train skips this leg's boarding / alighting station */
    val originCancelled: Boolean,
    val destinationCancelled: Boolean,
    val originPlatformChanged: Boolean,
    val destinationPlatformChanged: Boolean,
    val delay: Int,
    val position: TrainPosition?,
    /** The first wagon's type code (DD, EMU, SIM), when the API knows it */
    val carType: String?,
    val composition: TrainComposition? = null,
)

@Immutable
data class Wagon(val id: Long, val position: Int, val accessible: Boolean, val bicycle: Boolean)

/** The train's cars (Israel Rail's `visaWagonData`), for the train info sheet. */
@Immutable
data class TrainComposition(val wagons: List<Wagon>, val cars: Int?, val seats: Int?)

@Immutable
data class OvertakingRoute(
    val departureTime: LocalDateTime,
    val arrivalTime: LocalDateTime,
    val trainNumbers: List<Int>,
)

@Immutable
data class RouteItem(
    val departureTime: LocalDateTime,
    val arrivalTime: LocalDateTime,
    val trains: List<Train>,
    val delay: Int,
    val isCancelled: Boolean,
    val isMuchLonger: Boolean = false,
    val isMuchShorter: Boolean = false,
    /** A later train that arrives sooner with no more changes: the rider is better off waiting for it */
    val overtakenBy: OvertakingRoute? = null,
    /** Change station the rider picked */
    val viaStationId: String? = null,
) {
    /** Set by [withDurationFlags] so single-day [organizeRouteResults] can skip a redundant second pass. */
    @Volatile @JvmField internal var durationFlagsApplied: Boolean = false

    val isExchange: Boolean get() = trains.size > 1

    // Cached hot properties: avoids repeated ZoneId lookups, List allocations, and String concatenations during sort/list render
    @Volatile private var cachedDurationMillis: Long = Long.MIN_VALUE
    val durationMillis: Long
        get() {
            val cached = cachedDurationMillis
            if (cached != Long.MIN_VALUE) return cached
            return IsraelTime.betweenMillis(departureTime, arrivalTime).also { cachedDurationMillis = it }
        }

    val durationMinutes: Long get() = durationMillis / 60_000L

    @Volatile private var cachedTrainNumbers: List<Int>? = null
    val trainNumbers: List<Int>
        get() = cachedTrainNumbers ?: when (trains.size) {
            1 -> listOf(trains[0].trainNumber)
            2 -> listOf(trains[0].trainNumber, trains[1].trainNumber)
            else -> trains.map { it.trainNumber }
        }.also { cachedTrainNumbers = it }

    @Volatile private var cachedId: String? = null

    /** Train numbers repeat daily, so the departure time tells days apart. */
    val id: String
        get() = cachedId ?: buildString(28) {
            append(departureTime)
            append('-')
            for (i in 0 until trains.size) {
                if (i > 0) append(',')
                append(trains[i].trainNumber)
            }
        }.also { cachedId = it }
}

enum class ResultType { Normal, DifferentDate, DifferentHour }

@Immutable
data class RouteSearchResult(
    val routes: List<RouteItem>,
    val requestedTime: LocalDateTime,
    /** The timetable's service day can also include departures before 02:00 the following day. */
    val resolvedTime: LocalDateTime,
    val resultType: ResultType,
)

enum class DateType(val value: String) { Departure("departure"), Arrival("arrival") }
