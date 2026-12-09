package com.betterrail.data.routes

import okio.BufferedSource
import java.io.EOFException
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Single-pass streaming JSON decoder for `searchTrainForMobile` responses directly into [RouteItem]s.
 *
 * Reads directly from OkHttp's byte stream in 16 KB chunks:
 * - Zero full-body String allocation
 * - Zero intermediate API DTO (`ApiTravel`/`ApiTrain`/`ApiStopStation`/`ApiRouteStation`/`ApiWagon`) allocations
 * - Zero allocations for unknown keys/values (skipped at raw byte level)
 * - Direct ASCII byte -> `LocalDateTime` parsing without allocating timestamp Strings
 */
internal object TimetableStreamParser {

    fun parse(
        source: BufferedSource,
        requestDate: LocalDate,
        viaStationId: String? = null,
        isKnownStation: (Int) -> Boolean,
    ): List<RouteItem>? = parse(source.inputStream(), requestDate, viaStationId, isKnownStation)

    fun parse(
        stream: InputStream,
        requestDate: LocalDate,
        viaStationId: String? = null,
        isKnownStation: (Int) -> Boolean,
    ): List<RouteItem>? {
        val reader = FastJsonReader(stream)
        val rawTravels = parseResponse(reader, requestDate, viaStationId, isKnownStation)
        // Consume any trailing whitespace / gzip trailer to EOF so OkHttp returns the socket to its keep-alive pool.
        reader.drainToEof()
        return rawTravels?.let { withDurationFlags(it) }
    }

    private fun parseResponse(
        r: FastJsonReader,
        requestDate: LocalDate,
        viaStationId: String?,
        isKnownStation: (Int) -> Boolean,
    ): List<RouteItem>? {
        if (!r.consumeObjectStart()) return null
        var travels: ArrayList<RouteItem>? = null
        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            if (r.keyEquals(kLen, "result")) {
                travels = parseResult(r, requestDate, viaStationId, isKnownStation)
            } else {
                r.skipValue()
            }
            r.consumeComma()
        }
        return travels
    }

    private fun parseResult(
        r: FastJsonReader,
        requestDate: LocalDate,
        viaStationId: String?,
        isKnownStation: (Int) -> Boolean,
    ): ArrayList<RouteItem>? {
        if (r.consumeNull()) return null
        if (!r.consumeObjectStart()) return null
        var travels: ArrayList<RouteItem>? = null
        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            if (r.keyEquals(kLen, "travels")) {
                if (r.consumeNull()) {
                    travels = null
                } else {
                    travels = ArrayList(128)
                    r.expectArrayStart()
                    while (!r.consumeArrayEnd()) {
                        parseTravel(r, requestDate, viaStationId, isKnownStation)?.let { travels.add(it) }
                        r.consumeComma()
                    }
                }
            } else {
                r.skipValue()
            }
            r.consumeComma()
        }
        return travels
    }

    private fun parseTravel(
        r: FastJsonReader,
        requestDate: LocalDate,
        viaStationId: String?,
        isKnownStation: (Int) -> Boolean,
    ): RouteItem? {
        if (r.consumeNull()) return null
        r.expectObjectStart()
        var dep: LocalDateTime? = null
        var arr: LocalDateTime? = null
        var trains: ArrayList<Train>? = null
        var invalid = false

        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            when {
                r.keyEquals(kLen, "departureTime") -> {
                    val parsed = r.readIsoDateTimeOrNull()
                    if (parsed == null) invalid = true else dep = parsed
                }
                r.keyEquals(kLen, "arrivalTime") -> {
                    val parsed = r.readIsoDateTimeOrNull()
                    if (parsed == null) invalid = true else arr = parsed
                }
                r.keyEquals(kLen, "trains") -> {
                    if (r.consumeNull()) {
                        trains = null
                    } else {
                        val list = ArrayList<Train>(2)
                        r.expectArrayStart()
                        while (!r.consumeArrayEnd()) {
                            val train = parseTrain(r, isKnownStation)
                            if (train == null) invalid = true else list.add(train)
                            r.consumeComma()
                        }
                        trains = list
                    }
                }
                else -> r.skipValue()
            }
            r.consumeComma()
        }

        if (invalid || dep == null || arr == null || trains == null || trains.isEmpty()) return null
        if (!RouteApi.isOnServiceDay(dep, requestDate)) return null

        var anyCancelled = false
        for (i in 0 until trains.size) {
            val t = trains[i]
            if (t.isCancelled || t.originCancelled || t.destinationCancelled) {
                anyCancelled = true
                break
            }
        }
        return RouteItem(
            departureTime = dep,
            arrivalTime = arr,
            trains = trains,
            delay = trains[0].delay,
            isCancelled = anyCancelled,
            viaStationId = viaStationId,
        )
    }

    private fun parseTrain(r: FastJsonReader, isKnownStation: (Int) -> Boolean): Train? {
        if (r.consumeNull()) return null
        r.expectObjectStart()
        var trainNumber = 0
        var hasTrainNumber = false
        var originStation = 0
        var hasOriginStation = false
        var destinationStation = 0
        var hasDestinationStation = false
        var originPlatform = 0
        var destPlatform = 0
        var dep: LocalDateTime? = null
        var arr: LocalDateTime? = null
        var stopStations: List<StopStation> = emptyList()
        var routeStations: List<RouteStation> = emptyList()
        var position: TrainPosition? = null
        var composition: TrainComposition? = null
        var carType: String? = null
        var isCancelled = false
        var actualLastStationId: Int? = null
        var originPlatformChanged = false
        var destPlatformChanged = false
        var invalid = false

        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            when (kLen) {
                11 -> when {
                    r.keyEquals(kLen, "trainNumber") -> {
                        val v = r.readIntOrSentinel()
                        if (v != Int.MIN_VALUE) { trainNumber = v; hasTrainNumber = true }
                    }
                    r.keyEquals(kLen, "arrivalTime") -> {
                        val parsed = r.readIsoDateTimeOrNull()
                        if (parsed == null) invalid = true else arr = parsed
                    }
                    r.keyEquals(kLen, "isCancelled") -> isCancelled = r.readBooleanOrDefault(false)
                    else -> r.skipValue()
                }
                12 -> when {
                    r.keyEquals(kLen, "orignStation") -> {
                        val v = r.readIntOrSentinel()
                        if (v != Int.MIN_VALUE) { originStation = v; hasOriginStation = true }
                    }
                    r.keyEquals(kLen, "destPlatform") -> destPlatform = r.readIntOrDefault(0)
                    r.keyEquals(kLen, "stopStations") -> {
                        if (!r.consumeNull()) {
                            val list = ArrayList<StopStation>(12)
                            r.expectArrayStart()
                            while (!r.consumeArrayEnd()) {
                                val stop = parseStopStation(r)
                                if (stop == null) invalid = true else list.add(stop)
                                r.consumeComma()
                            }
                            stopStations = list
                        }
                    }
                    else -> r.skipValue()
                }
                13 -> when {
                    r.keyEquals(kLen, "departureTime") -> {
                        val parsed = r.readIsoDateTimeOrNull()
                        if (parsed == null) invalid = true else dep = parsed
                    }
                    r.keyEquals(kLen, "routeStations") -> {
                        if (!r.consumeNull()) {
                            val list = ArrayList<RouteStation>(16)
                            r.expectArrayStart()
                            while (!r.consumeArrayEnd()) {
                                val rs = parseRouteStation(r)
                                if (rs == null) invalid = true else list.add(rs)
                                r.consumeComma()
                            }
                            routeStations = list
                        }
                    }
                    r.keyEquals(kLen, "trainPosition") -> position = parseTrainPosition(r)
                    r.keyEquals(kLen, "visaWagonData") -> {
                        if (!r.consumeNull()) {
                            r.expectObjectStart()
                            var totkr: Int? = null
                            var seatplaces: Int? = null
                            var wagons: List<Wagon> = emptyList()
                            while (!r.consumeObjectEnd()) {
                                val wkLen = r.readKeyBytes()
                                r.expectColon()
                                when (wkLen) {
                                    5 -> if (r.keyEquals(wkLen, "totkr")) totkr = r.readNullableInt() else r.skipValue()
                                    6 -> if (r.keyEquals(wkLen, "wagons")) {
                                        if (!r.consumeNull()) {
                                            val wList = ArrayList<Wagon>(8)
                                            r.expectArrayStart()
                                            var idx = 0
                                            while (!r.consumeArrayEnd()) {
                                                if (r.consumeNull()) {
                                                    r.consumeComma()
                                                    continue
                                                }
                                                r.expectObjectStart()
                                                var krsid = 0L
                                                var shurA2 = 0
                                                var krsG3: String? = null
                                                var handicapped = false
                                                var bicycle = false
                                                while (!r.consumeObjectEnd()) {
                                                    val fkLen = r.readKeyBytes()
                                                    r.expectColon()
                                                    when (fkLen) {
                                                        5 -> when {
                                                            r.keyEquals(fkLen, "krsid") -> krsid = r.readLongOrDefault(0L)
                                                            r.keyEquals(fkLen, "krsG3") -> {
                                                                if (idx == 0) krsG3 = r.readNullableString() else r.skipValue()
                                                            }
                                                            else -> r.skipValue()
                                                        }
                                                        6 -> if (r.keyEquals(fkLen, "shurA2")) shurA2 = r.readIntOrDefault(0) else r.skipValue()
                                                        7 -> if (r.keyEquals(fkLen, "bicycle")) bicycle = r.readBooleanOrDefault(false) else r.skipValue()
                                                        11 -> if (r.keyEquals(fkLen, "handicapped")) handicapped = r.readBooleanOrDefault(false) else r.skipValue()
                                                        else -> r.skipValue()
                                                    }
                                                    r.consumeComma()
                                                }
                                                if (idx == 0) carType = krsG3
                                                wList.add(Wagon(krsid, shurA2, handicapped, bicycle))
                                                idx++
                                                r.consumeComma()
                                            }
                                            wagons = wList
                                        }
                                    } else r.skipValue()
                                    10 -> if (r.keyEquals(wkLen, "seatplaces")) seatplaces = r.readNullableInt() else r.skipValue()
                                    else -> r.skipValue()
                                }
                                r.consumeComma()
                            }
                            composition = TrainComposition(wagons, totkr, seatplaces)
                        }
                    }
                    else -> r.skipValue()
                }
                14 -> if (r.keyEquals(kLen, "originPlatform")) originPlatform = r.readIntOrDefault(0) else r.skipValue()
                18 -> if (r.keyEquals(kLen, "destinationStation")) {
                    val v = r.readIntOrSentinel()
                    if (v != Int.MIN_VALUE) { destinationStation = v; hasDestinationStation = true }
                } else r.skipValue()
                19 -> when {
                    r.keyEquals(kLen, "actualLastStationId") -> actualLastStationId = r.readNullableInt()
                    r.keyEquals(kLen, "destPlatformChanged") -> destPlatformChanged = r.readBooleanOrDefault(false)
                    else -> r.skipValue()
                }
                21 -> if (r.keyEquals(kLen, "originPlatformChanged")) originPlatformChanged = r.readBooleanOrDefault(false) else r.skipValue()
                else -> r.skipValue()
            }
            r.consumeComma()
        }

        if (invalid || !hasTrainNumber || !hasOriginStation || !hasDestinationStation || dep == null || arr == null) {
            return null
        }

        val scheduledLast = if (routeStations.isNotEmpty()) routeStations[routeStations.size - 1].stationId else null
        val lastStop = if (actualLastStationId != null && isKnownStation(actualLastStationId)) actualLastStationId else scheduledLast
        var originCancelled = false
        var destCancelled = false
        var foundOrigin = false
        var foundDest = false
        for (i in 0 until routeStations.size) {
            val rs = routeStations[i]
            if (!foundOrigin && rs.stationId == originStation) {
                originCancelled = rs.cancelled
                foundOrigin = true
            }
            if (!foundDest && rs.stationId == destinationStation) {
                destCancelled = rs.cancelled
                foundDest = true
            }
            if (foundOrigin && foundDest) break
        }

        return Train(
            trainNumber = trainNumber,
            originStationId = originStation,
            destinationStationId = destinationStation,
            departureTime = dep,
            arrivalTime = arr,
            originPlatform = originPlatform,
            destinationPlatform = destPlatform,
            stopStations = stopStations,
            routeStations = routeStations,
            lastStopStationId = lastStop,
            isLastStopChanged = lastStop != scheduledLast,
            isCancelled = isCancelled,
            originCancelled = originCancelled,
            destinationCancelled = destCancelled,
            originPlatformChanged = originPlatformChanged,
            destinationPlatformChanged = destPlatformChanged,
            delay = position?.delayMinutes ?: 0,
            position = position,
            carType = carType,
            composition = composition,
        )
    }

    private fun parseStopStation(r: FastJsonReader): StopStation? {
        if (r.consumeNull()) return null
        r.expectObjectStart()
        var stationId = 0
        var hasStationId = false
        var arr: LocalDateTime? = null
        var dep: LocalDateTime? = null
        var platform = 0
        var platformChanged = false
        var cancelled = false
        var invalid = false

        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            when (kLen) {
                8 -> if (r.keyEquals(kLen, "platform")) platform = r.readIntOrDefault(0) else r.skipValue()
                9 -> when {
                    r.keyEquals(kLen, "stationId") -> {
                        val v = r.readIntOrSentinel()
                        if (v != Int.MIN_VALUE) { stationId = v; hasStationId = true }
                    }
                    r.keyEquals(kLen, "cancelled") -> cancelled = r.readBooleanOrDefault(false)
                    else -> r.skipValue()
                }
                11 -> if (r.keyEquals(kLen, "arrivalTime")) {
                    val parsed = r.readIsoDateTimeOrNull()
                    if (parsed == null) invalid = true else arr = parsed
                } else r.skipValue()
                13 -> if (r.keyEquals(kLen, "departureTime")) {
                    val parsed = r.readIsoDateTimeOrNull()
                    if (parsed == null) invalid = true else dep = parsed
                } else r.skipValue()
                15 -> if (r.keyEquals(kLen, "platformChanged")) platformChanged = r.readBooleanOrDefault(false) else r.skipValue()
                else -> r.skipValue()
            }
            r.consumeComma()
        }
        if (invalid || !hasStationId || arr == null || dep == null) return null
        return StopStation(stationId, arr, dep, platform, platformChanged, cancelled)
    }

    private fun parseRouteStation(r: FastJsonReader): RouteStation? {
        if (r.consumeNull()) return null
        r.expectObjectStart()
        var stationId = 0
        var hasStationId = false
        var arrivalTime: String? = null
        var platform = 0
        var platformChanged = false
        var cancelled = false

        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            when (kLen) {
                8 -> if (r.keyEquals(kLen, "platform")) platform = r.readIntOrDefault(0) else r.skipValue()
                9 -> when {
                    r.keyEquals(kLen, "stationId") -> {
                        val v = r.readIntOrSentinel()
                        if (v != Int.MIN_VALUE) { stationId = v; hasStationId = true }
                    }
                    r.keyEquals(kLen, "cancelled") -> cancelled = r.readBooleanOrDefault(false)
                    else -> r.skipValue()
                }
                11 -> if (r.keyEquals(kLen, "arrivalTime")) arrivalTime = r.readNullableString() else r.skipValue()
                15 -> if (r.keyEquals(kLen, "platformChanged")) platformChanged = r.readBooleanOrDefault(false) else r.skipValue()
                else -> r.skipValue()
            }
            r.consumeComma()
        }
        if (!hasStationId || arrivalTime == null) return null
        return RouteStation(stationId, arrivalTime, platform, platformChanged, cancelled)
    }

    private fun parseTrainPosition(r: FastJsonReader): TrainPosition? {
        if (r.consumeNull()) return null
        r.expectObjectStart()
        var calcDiffMinutes = 0
        var currentLastStation: Int? = null
        var nextStation: Int? = null
        while (!r.consumeObjectEnd()) {
            val kLen = r.readKeyBytes()
            r.expectColon()
            when {
                r.keyEquals(kLen, "calcDiffMinutes") -> calcDiffMinutes = r.readIntOrDefault(0)
                r.keyEquals(kLen, "currentLastStation") -> currentLastStation = r.readNullableInt()
                r.keyEquals(kLen, "nextStation") -> nextStation = r.readNullableInt()
                else -> r.skipValue()
            }
            r.consumeComma()
        }
        return TrainPosition(calcDiffMinutes, currentLastStation, nextStation)
    }

    /** Cached "HH:mm" strings (1440 slots) eliminating ~4,500 String allocations per full-day timetable parse. */
    private val HHMM_CACHE = arrayOfNulls<String>(24 * 60)

    /** Cached LocalTime(h, m, 0) instances (1440 slots) eliminating ~7,100 LocalTime allocations per full-day parse. */
    private val LOCAL_TIME_HHMM = arrayOfNulls<java.time.LocalTime>(24 * 60)

    private fun cachedLocalTime(h: Int, m: Int, s: Int): java.time.LocalTime {
        if (s != 0) return java.time.LocalTime.of(h, m, s)
        val idx = h * 60 + m
        return LOCAL_TIME_HHMM[idx] ?: java.time.LocalTime.of(h, m, 0).also { LOCAL_TIME_HHMM[idx] = it }
    }

    private fun cachedHhMm(h: Int, m: Int): String {
        val idx = h * 60 + m
        HHMM_CACHE[idx]?.let { return it }
        val chars = charArrayOf(
            ('0'.code + h / 10).toChar(),
            ('0'.code + h % 10).toChar(),
            ':',
            ('0'.code + m / 10).toChar(),
            ('0'.code + m % 10).toChar(),
        )
        return String(chars).also { HHMM_CACHE[idx] = it }
    }

    /**
     * Minimal, allocation-free buffered UTF-8 JSON reader tuned for Israel Railways timetable payloads.
     */
    private class FastJsonReader(private val input: InputStream) {
        private val buf = ByteArray(32 * 1024)
        private var pos = 0
        private var limit = 0
        private var keyBuf = ByteArray(64)
        private var keyArr: ByteArray = buf
        private var keyStart = 0
        private var strBuf = ByteArray(128)
        private var lastYear = -1
        private var lastMonth = -1
        private var lastDay = -1
        private var lastDate: LocalDate? = null

        private fun fill(): Boolean {
            pos = 0
            limit = input.read(buf, 0, buf.size)
            return limit > 0
        }

        /** Drains trailing bytes (e.g. gzip CRC/ISIZE trailer) until EOF so OkHttp reuses pooled connections. */
        fun drainToEof() {
            while (fill()) { /* consume to EOF */ }
        }

        private fun nextByte(): Int {
            if (pos >= limit && !fill()) return -1
            return buf[pos++].toInt() and 0xFF
        }

        private fun peekNonWs(): Int {
            val p0 = pos
            if (p0 < limit) {
                val c0 = buf[p0].toInt() and 0xFF
                if (c0 > 32) return c0
            }
            while (true) {
                val b = buf
                var p = pos
                val lim = limit
                while (p < lim) {
                    val ch = b[p].toInt() and 0xFF
                    if (ch > 32) {
                        pos = p
                        return ch
                    }
                    p++
                }
                pos = p
                if (!fill()) return -1
            }
        }

        fun consumeObjectStart(): Boolean {
            if (pos < limit && buf[pos] == '{'.code.toByte()) { pos++; return true }
            if (peekNonWs() != '{'.code) return false
            pos++
            return true
        }

        fun expectObjectStart() {
            if (!consumeObjectStart()) throw IllegalArgumentException("Expected '{'")
        }

        fun consumeObjectEnd(): Boolean {
            val p = pos
            if (p < limit) {
                val b = buf[p]
                if (b == '}'.code.toByte()) { pos = p + 1; return true }
                if (b > 32) return false
            }
            if (peekNonWs() != '}'.code) return false
            pos++
            return true
        }

        fun expectArrayStart() {
            if (pos < limit && buf[pos] == '['.code.toByte()) { pos++; return }
            if (peekNonWs() != '['.code) throw IllegalArgumentException("Expected '['")
            pos++
        }

        fun consumeArrayEnd(): Boolean {
            val p = pos
            if (p < limit) {
                val b = buf[p]
                if (b == ']'.code.toByte()) { pos = p + 1; return true }
                if (b > 32) return false
            }
            if (peekNonWs() != ']'.code) return false
            pos++
            return true
        }

        fun expectColon() {
            if (pos < limit && buf[pos] == ':'.code.toByte()) { pos++; return }
            if (peekNonWs() != ':'.code) throw IllegalArgumentException("Expected ':'")
            pos++
        }

        fun consumeComma() {
            val p = pos
            if (p < limit) {
                val b = buf[p]
                if (b == ','.code.toByte()) { pos = p + 1; return }
                if (b > 32) return
            }
            if (peekNonWs() == ','.code) pos++
        }

        fun consumeNull(): Boolean {
            val p = pos
            if (p < limit) {
                val b = buf[p]
                if (b > 32 && b != 'n'.code.toByte()) return false
            }
            if (peekNonWs() != 'n'.code) return false
            pos++
            if (nextByte() != 'u'.code || nextByte() != 'l'.code || nextByte() != 'l'.code) {
                throw IllegalArgumentException("Invalid null literal")
            }
            return true
        }

        fun readKeyBytes(): Int {
            if (pos < limit && buf[pos] == '"'.code.toByte()) {
                pos++
            } else {
                if (peekNonWs() != '"'.code) throw IllegalArgumentException("Expected '\"' for key")
                pos++
            }
            // Zero-copy fast path: entire unescaped key + ':' sits inside current buffer (>99.9% of keys)
            val start = pos
            var p = start
            val b = buf
            val lim = limit
            while (p < lim) {
                val ch = b[p]
                if (ch == '"'.code.toByte()) {
                    val len = p - start
                    pos = p + 1
                    // If ':' is immediately in buffer right after key, expectColon() won't refill buf -> safe zero-copy!
                    if (pos < lim && b[pos] == ':'.code.toByte()) {
                        keyArr = b
                        keyStart = start
                        return len
                    }
                    if (len > keyBuf.size) keyBuf = ByteArray(maxOf(len * 2, 64))
                    if (len > 0) System.arraycopy(b, start, keyBuf, 0, len)
                    keyArr = keyBuf
                    keyStart = 0
                    return len
                }
                if (ch == '\\'.code.toByte()) break
                p++
            }
            var len = p - start
            if (len > keyBuf.size) keyBuf = ByteArray(maxOf(len * 2, 64))
            if (len > 0) System.arraycopy(b, start, keyBuf, 0, len)
            pos = p
            while (true) {
                if (pos >= limit && !fill()) throw EOFException("Unterminated key string")
                val ch = buf[pos++]
                if (ch == '"'.code.toByte()) {
                    keyArr = keyBuf
                    keyStart = 0
                    return len
                }
                if (ch == '\\'.code.toByte()) {
                    val escaped = readEscapedChar()
                    if (len >= keyBuf.size) keyBuf = keyBuf.copyOf(keyBuf.size * 2)
                    keyBuf[len++] = escaped.code.toByte()
                } else {
                    if (len >= keyBuf.size) keyBuf = keyBuf.copyOf(keyBuf.size * 2)
                    keyBuf[len++] = ch
                }
            }
        }

        fun keyEquals(len: Int, target: String): Boolean {
            if (len != target.length) return false
            val ka = keyArr
            val ks = keyStart
            for (i in 0 until len) {
                if (ka[ks + i].toInt() != target[i].code) return false
            }
            return true
        }

        fun readIntOrDefault(default: Int): Int {
            val v = readIntOrSentinel()
            return if (v == Int.MIN_VALUE) default else v
        }

        fun readNullableInt(): Int? {
            val v = readIntOrSentinel()
            return if (v == Int.MIN_VALUE) null else v
        }

        /** Zero-boxing integer reader; returns [Int.MIN_VALUE] for JSON `null` or unparseable string. */
        fun readIntOrSentinel(): Int {
            val c = peekNonWs()
            if (c == 'n'.code) {
                consumeNull()
                return Int.MIN_VALUE
            }
            if (c == '"'.code) {
                val s = readNullableString()
                return s?.toIntOrNull() ?: Int.MIN_VALUE
            }
            var neg = false
            var b = c
            if (b == '-'.code) {
                neg = true
                pos++
                b = nextByte()
            } else {
                pos++
            }
            if (b !in '0'.code..'9'.code) throw IllegalArgumentException("Expected integer")
            var value = b - '0'.code
            val arr = buf
            var p = pos
            val lim = limit
            while (p < lim) {
                val d = arr[p].toInt() and 0xFF
                if (d in '0'.code..'9'.code) {
                    p++
                    value = value * 10 + (d - '0'.code)
                } else if (d == '.'.code || d == 'e'.code || d == 'E'.code) {
                    pos = p
                    skipRemainingNumber()
                    return if (neg) -value else value
                } else {
                    pos = p
                    return if (neg) -value else value
                }
            }
            pos = p
            while (true) {
                if (pos >= limit && !fill()) break
                val d = buf[pos].toInt() and 0xFF
                if (d in '0'.code..'9'.code) {
                    pos++
                    value = value * 10 + (d - '0'.code)
                } else if (d == '.'.code || d == 'e'.code || d == 'E'.code) {
                    skipRemainingNumber()
                    break
                } else {
                    break
                }
            }
            return if (neg) -value else value
        }

        fun readLongOrDefault(default: Long): Long {
            val c = peekNonWs()
            if (c == 'n'.code) {
                consumeNull()
                return default
            }
            if (c == '"'.code) {
                return readNullableString()?.toLongOrNull() ?: default
            }
            var neg = false
            var b = c
            if (b == '-'.code) {
                neg = true
                pos++
                b = nextByte()
            } else {
                pos++
            }
            if (b !in '0'.code..'9'.code) throw IllegalArgumentException("Expected long")
            var value = (b - '0'.code).toLong()
            while (true) {
                if (pos >= limit && !fill()) break
                val d = buf[pos].toInt() and 0xFF
                if (d in '0'.code..'9'.code) {
                    pos++
                    value = value * 10L + (d - '0'.code)
                } else if (d == '.'.code || d == 'e'.code || d == 'E'.code) {
                    skipRemainingNumber()
                    break
                } else {
                    break
                }
            }
            return if (neg) -value else value
        }

        fun readBooleanOrDefault(default: Boolean): Boolean {
            return when (peekNonWs()) {
                'n'.code -> { consumeNull(); default }
                't'.code -> {
                    pos++
                    if (nextByte() != 'r'.code || nextByte() != 'u'.code || nextByte() != 'e'.code) {
                        throw IllegalArgumentException("Invalid true")
                    }
                    true
                }
                'f'.code -> {
                    pos++
                    if (nextByte() != 'a'.code || nextByte() != 'l'.code || nextByte() != 's'.code || nextByte() != 'e'.code) {
                        throw IllegalArgumentException("Invalid false")
                    }
                    false
                }
                else -> throw IllegalArgumentException("Expected boolean")
            }
        }

        /**
         * Reads a JSON ISO-8601 date-time string directly into [LocalDateTime] with zero String allocation on the
         * standard `"YYYY-MM-DDTHH:MM:SS"` format. Returns null if the token is JSON null or unparseable.
         */
        fun readIsoDateTimeOrNull(): LocalDateTime? {
            val c = peekNonWs()
            if (c == 'n'.code) {
                consumeNull()
                return null
            }
            if (c != '"'.code) {
                skipValue()
                return null
            }
            pos++
            // Fast path: 19 ASCII bytes + closing '"' all inside current buffer
            if (pos + 20 <= limit && buf[pos + 19] == '"'.code.toByte()) {
                val p = pos
                val b = buf
                if (b[p + 4] == '-'.code.toByte() && b[p + 7] == '-'.code.toByte() &&
                    b[p + 10] == 'T'.code.toByte() && b[p + 13] == ':'.code.toByte() && b[p + 16] == ':'.code.toByte()
                ) {
                    val parsed = parse19Ascii(b, p)
                    if (parsed != null) {
                        pos = p + 20
                        return parsed
                    }
                }
            }
            // General path (crosses buffer boundary, fractional seconds, or malformed)
            val s = readStringAfterOpenQuote()
            return runCatching { com.betterrail.data.time.IsraelTime.parseIsoLocalDateTime(s) }.getOrNull()
        }

        private fun parse19Ascii(b: ByteArray, p: Int): LocalDateTime? {
            val y1 = b[p] - '0'.code
            val y2 = b[p + 1] - '0'.code
            val y3 = b[p + 2] - '0'.code
            val y4 = b[p + 3] - '0'.code
            val mo1 = b[p + 5] - '0'.code
            val mo2 = b[p + 6] - '0'.code
            val d1 = b[p + 8] - '0'.code
            val d2 = b[p + 9] - '0'.code
            val h1 = b[p + 11] - '0'.code
            val h2 = b[p + 12] - '0'.code
            val mi1 = b[p + 14] - '0'.code
            val mi2 = b[p + 15] - '0'.code
            val s1 = b[p + 17] - '0'.code
            val s2 = b[p + 18] - '0'.code
            if ((y1 or y2 or y3 or y4 or mo1 or mo2 or d1 or d2 or h1 or h2 or mi1 or mi2 or s1 or s2) < 0) return null
            if (y1 > 9 || y2 > 9 || y3 > 9 || y4 > 9 || mo1 > 9 || mo2 > 9 || d1 > 9 || d2 > 9 ||
                h1 > 9 || h2 > 9 || mi1 > 9 || mi2 > 9 || s1 > 9 || s2 > 9
            ) return null
            val year = y1 * 1000 + y2 * 100 + y3 * 10 + y4
            val month = mo1 * 10 + mo2
            val day = d1 * 10 + d2
            val hour = h1 * 10 + h2
            val minute = mi1 * 10 + mi2
            val second = s1 * 10 + s2
            if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
            return try {
                val date = if (year == lastYear && month == lastMonth && day == lastDay) {
                    lastDate!!
                } else {
                    LocalDate.of(year, month, day).also {
                        lastYear = year; lastMonth = month; lastDay = day; lastDate = it
                    }
                }
                LocalDateTime.of(date, cachedLocalTime(hour, minute, second))
            } catch (_: Exception) {
                null
            }
        }

        fun readNullableString(): String? {
            val c = peekNonWs()
            if (c == 'n'.code) {
                consumeNull()
                return null
            }
            if (c != '"'.code) throw IllegalArgumentException("Expected string")
            pos++
            return readStringAfterOpenQuote()
        }

        private fun readStringAfterOpenQuote(): String {
            // Ultra-fast path for 5-char "HH:mm" routeStation arrivalTime strings (zero String allocation via 1440-slot cache)
            val start = pos
            val b = buf
            val lim = limit
            if (start + 6 <= lim && b[start + 5] == '"'.code.toByte() && b[start + 2] == ':'.code.toByte()) {
                val h1 = b[start] - '0'.code
                val h2 = b[start + 1] - '0'.code
                val m1 = b[start + 3] - '0'.code
                val m2 = b[start + 4] - '0'.code
                if ((h1 or h2 or m1 or m2) >= 0 && h1 <= 9 && h2 <= 9 && m1 <= 9 && m2 <= 9) {
                    val h = h1 * 10 + h2
                    val m = m1 * 10 + m2
                    if (h in 0..23 && m in 0..59) {
                        pos = start + 6
                        return cachedHhMm(h, m)
                    }
                }
            }
            // Fast scan within current buffer for unescaped strings (covers >99% of strings like "DD")
            var p = start
            var nonAscii = false
            while (p < lim) {
                val ch = b[p]
                if (ch == '"'.code.toByte()) {
                    pos = p + 1
                    return String(b, start, p - start, if (nonAscii) Charsets.UTF_8 else Charsets.ISO_8859_1)
                }
                if (ch == '\\'.code.toByte()) break
                if (ch < 0) nonAscii = true
                p++
            }
            // Slow path: crosses buffer boundary or contains escapes
            var len = p - start
            if (len > strBuf.size) strBuf = ByteArray(maxOf(len * 2, 128))
            if (len > 0) System.arraycopy(b, start, strBuf, 0, len)
            pos = p
            var hasEscapes = false
            val chars = if (pos < lim && b[pos] == '\\'.code.toByte()) {
                hasEscapes = true
                StringBuilder(len + 16).apply {
                    if (len > 0) append(String(strBuf, 0, len, Charsets.UTF_8))
                }
            } else {
                null
            }
            if (hasEscapes) {
                val sb = chars!!
                while (true) {
                    val ch = nextByte()
                    if (ch < 0) throw EOFException("Unterminated string")
                    if (ch == '"'.code) return sb.toString()
                    if (ch == '\\'.code) {
                        sb.append(readEscapedChar())
                    } else if (ch < 0x80) {
                        sb.append(ch.toChar())
                    } else {
                        // Collect UTF-8 multibyte sequence
                        sb.append(readUtf8Char(ch))
                    }
                }
            } else {
                while (true) {
                    if (pos >= limit && !fill()) throw EOFException("Unterminated string")
                    val ch = buf[pos++]
                    if (ch == '"'.code.toByte()) return String(strBuf, 0, len, Charsets.UTF_8)
                    if (ch == '\\'.code.toByte()) {
                        val sb = StringBuilder(len + 16)
                        if (len > 0) sb.append(String(strBuf, 0, len, Charsets.UTF_8))
                        sb.append(readEscapedChar())
                        while (true) {
                            val next = nextByte()
                            if (next < 0) throw EOFException("Unterminated string")
                            if (next == '"'.code) return sb.toString()
                            if (next == '\\'.code) sb.append(readEscapedChar())
                            else if (next < 0x80) sb.append(next.toChar())
                            else sb.append(readUtf8Char(next))
                        }
                    }
                    if (len >= strBuf.size) strBuf = strBuf.copyOf(strBuf.size * 2)
                    strBuf[len++] = ch
                }
            }
        }

        private fun readUtf8Char(first: Int): Char {
            return when {
                first and 0xE0 == 0xC0 -> {
                    val b2 = nextByte()
                    (((first and 0x1F) shl 6) or (b2 and 0x3F)).toChar()
                }
                first and 0xF0 == 0xE0 -> {
                    val b2 = nextByte()
                    val b3 = nextByte()
                    (((first and 0x0F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)).toChar()
                }
                else -> {
                    // 4-byte UTF-8 surrogate pair — rare; decode via UTF-8
                    val b2 = nextByte(); val b3 = nextByte(); val b4 = nextByte()
                    String(byteArrayOf(first.toByte(), b2.toByte(), b3.toByte(), b4.toByte()), Charsets.UTF_8)[0]
                }
            }
        }

        private fun readEscapedChar(): Char {
            return when (val e = nextByte()) {
                '"'.code -> '"'
                '\\'.code -> '\\'
                '/'.code -> '/'
                'b'.code -> '\b'
                'f'.code -> '\u000C'
                'n'.code -> '\n'
                'r'.code -> '\r'
                't'.code -> '\t'
                'u'.code -> {
                    val h = (hexDigit(nextByte()) shl 12) or (hexDigit(nextByte()) shl 8) or
                        (hexDigit(nextByte()) shl 4) or hexDigit(nextByte())
                    h.toChar()
                }
                else -> throw IllegalArgumentException("Invalid escape: $e")
            }
        }

        private fun hexDigit(c: Int): Int = when (c) {
            in '0'.code..'9'.code -> c - '0'.code
            in 'a'.code..'f'.code -> c - 'a'.code + 10
            in 'A'.code..'F'.code -> c - 'A'.code + 10
            else -> throw IllegalArgumentException("Invalid hex digit: $c")
        }

        fun skipValue() {
            when (val c = peekNonWs()) {
                '"'.code -> { pos++; skipStringAfterOpenQuote() }
                '{'.code -> {
                    pos++
                    while (!consumeObjectEnd()) {
                        if (peekNonWs() != '"'.code) throw IllegalArgumentException("Expected key in skipped object")
                        pos++
                        skipStringAfterOpenQuote()
                        expectColon()
                        skipValue()
                        consumeComma()
                    }
                }
                '['.code -> {
                    pos++
                    while (!consumeArrayEnd()) {
                        skipValue()
                        consumeComma()
                    }
                }
                't'.code -> { pos++; repeat(3) { nextByte() } }
                'f'.code -> { pos++; repeat(4) { nextByte() } }
                'n'.code -> { pos++; repeat(3) { nextByte() } }
                else -> {
                    if (c < 0) throw EOFException("Unexpected EOF")
                    pos++
                    skipRemainingNumber()
                }
            }
        }

        private fun skipStringAfterOpenQuote() {
            while (true) {
                while (pos < limit) {
                    val b = buf[pos++]
                    if (b == '"'.code.toByte()) return
                    if (b == '\\'.code.toByte()) {
                        val esc = nextByte()
                        if (esc == 'u'.code) repeat(4) { nextByte() }
                    }
                }
                if (!fill()) throw EOFException("Unterminated skipped string")
            }
        }

        private fun skipRemainingNumber() {
            while (true) {
                while (pos < limit) {
                    val b = buf[pos].toInt() and 0xFF
                    if (b == ','.code || b == '}'.code || b == ']'.code || b <= 32) return
                    pos++
                }
                if (!fill()) return
            }
        }
    }
}
