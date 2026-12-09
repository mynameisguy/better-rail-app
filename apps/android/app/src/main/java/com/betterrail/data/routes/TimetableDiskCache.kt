package com.betterrail.data.routes

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.Executors

/** A persisted day's timetable read back from disk for instant stale-while-revalidate display. */
data class CachedDayEntry(val routes: List<RouteItem>, val savedAtMs: Long)

/** Persistent cache for full-day timetables, keyed by `(originId, destinationId, date, viaStationId)`. */
interface TimetableCacheStore {
    fun read(originId: String, destinationId: String, date: LocalDate, viaStationId: String?, nowMs: Long): CachedDayEntry?
    fun write(originId: String, destinationId: String, date: LocalDate, viaStationId: String?, routes: List<RouteItem>, savedAtMs: Long)
    fun clear()
}

/**
 * Compact binary LRU disk cache for day timetables (`context.cacheDir/timetable_v1`).
 *
 * Uses a custom fixed-layout binary codec (no JSON, no reflection, no ISO date parsing) so a 160-route day loads in
 * ~1 ms on cold process restart, allowing the route list to render on frame 1 while live delays refresh in the background.
 */
class FileTimetableDiskCache(
    private val dir: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxAgeMs: Long = MAX_AGE_MS,
) : TimetableCacheStore {

    // Serializes writes/clears off the caller thread; reads check generation to stay race-free with clear()
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "BR-TimetableCache").apply { isDaemon = true } }
    @Volatile private var clearGeneration = 0

    override fun read(
        originId: String,
        destinationId: String,
        date: LocalDate,
        viaStationId: String?,
        nowMs: Long,
    ): CachedDayEntry? {
        val gen = clearGeneration
        val file = fileFor(originId, destinationId, date, viaStationId)
        if (!file.isFile) return null
        val entry = runCatching {
            DataInputStream(BufferedInputStream(file.inputStream(), 16 * 1024)).use { TimetableBinaryCodec.read(it) }
        }.getOrNull() ?: return null
        if (clearGeneration != gen) return null
        val age = nowMs - entry.savedAtMs
        if (age < 0 || age > maxAgeMs || entry.routes.isEmpty()) return null
        return entry
    }

    override fun write(
        originId: String,
        destinationId: String,
        date: LocalDate,
        viaStationId: String?,
        routes: List<RouteItem>,
        savedAtMs: Long,
    ) {
        if (routes.isEmpty()) return
        val gen = clearGeneration
        ioExecutor.execute {
            if (clearGeneration != gen) return@execute
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                val target = fileFor(originId, destinationId, date, viaStationId)
                val tmp = File(dir, "${target.name}.${System.nanoTime()}.tmp")
                DataOutputStream(BufferedOutputStream(tmp.outputStream(), 16 * 1024)).use {
                    TimetableBinaryCodec.write(it, routes, savedAtMs)
                }
                if (clearGeneration != gen) {
                    tmp.delete()
                    return@execute
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) tmp.delete()
                }
                pruneLocked()
            }
        }
    }

    override fun clear() {
        clearGeneration++
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
        }
        ioExecutor.execute {
            runCatching { dir.listFiles()?.forEach { it.delete() } }
        }
    }

    internal fun flushForTests() {
        ioExecutor.submit {}.get()
    }

    private fun pruneLocked() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".bin") } ?: return
        if (files.size <= maxEntries) return
        files.sortBy { it.lastModified() }
        val toDelete = files.size - maxEntries
        for (i in 0 until toDelete) files[i].delete()
    }

    private fun fileFor(originId: String, destinationId: String, date: LocalDate, viaStationId: String?): File {
        val safeVia = viaStationId?.filter { it.isLetterOrDigit() } ?: "direct"
        val safeOrigin = originId.filter { it.isLetterOrDigit() }
        val safeDest = destinationId.filter { it.isLetterOrDigit() }
        return File(dir, "${safeOrigin}_${safeDest}_${date}_${safeVia}.bin")
    }

    companion object {
        private const val MAX_ENTRIES = 16
        private const val MAX_AGE_MS = 6 * 60 * 60_000L
    }
}

internal object TimetableBinaryCodec {
    private const val MAGIC = 0x42525443 // "BRTC"
    private const val VERSION = 1
    private const val MAX_ROUTES = 5_000
    private const val MAX_TRAINS_PER_ROUTE = 16
    private const val MAX_WAGONS = 64
    private const val MAX_STOPS = 256

    // Shared immutable LocalTime cache for whole-minute timestamps (1,440 slots = every minute of the day)
    private val minuteTimes = Array<LocalTime?>(24 * 60) { null }

    private fun cachedMinuteTime(minuteOfDay: Int): LocalTime {
        minuteTimes[minuteOfDay]?.let { return it }
        return LocalTime.of(minuteOfDay / 60, minuteOfDay % 60).also { minuteTimes[minuteOfDay] = it }
    }

    private class DateTimeReader {
        private var lastEpochDay = Long.MIN_VALUE
        private var lastDate: LocalDate? = null

        fun read(inp: DataInputStream): LocalDateTime {
            val epochDay = inp.readInt().toLong()
            val secondOfDay = inp.readInt()
            val nano = inp.readInt()
            val date = if (epochDay == lastEpochDay) {
                lastDate!!
            } else {
                LocalDate.ofEpochDay(epochDay).also {
                    lastEpochDay = epochDay
                    lastDate = it
                }
            }
            val time = if (nano == 0 && secondOfDay in 0 until 86_400 && secondOfDay % 60 == 0) {
                cachedMinuteTime(secondOfDay / 60)
            } else {
                LocalTime.ofSecondOfDay(secondOfDay.toLong()).withNano(nano)
            }
            return LocalDateTime.of(date, time)
        }
    }

    private fun readBoundedCount(inp: DataInputStream, max: Int): Int {
        val count = inp.readInt()
        if (count < 0 || count > max) throw java.io.IOException("Invalid count $count (max $max)")
        return count
    }

    fun write(out: DataOutputStream, routes: List<RouteItem>, savedAtMs: Long) {
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeLong(savedAtMs)
        out.writeInt(routes.size)
        for (r in routes) {
            writeDateTime(out, r.departureTime)
            writeDateTime(out, r.arrivalTime)
            out.writeInt(r.delay)
            val flags = (if (r.isCancelled) 1 else 0) or
                (if (r.isMuchLonger) 2 else 0) or
                (if (r.isMuchShorter) 4 else 0) or
                (if (r.overtakenBy != null) 8 else 0) or
                (if (r.viaStationId != null) 16 else 0)
            out.writeByte(flags)
            r.overtakenBy?.let { ov ->
                writeDateTime(out, ov.departureTime)
                writeDateTime(out, ov.arrivalTime)
                out.writeInt(ov.trainNumbers.size)
                for (num in ov.trainNumbers) out.writeInt(num)
            }
            r.viaStationId?.let { out.writeUTF(it) }
            out.writeInt(r.trains.size)
            for (t in r.trains) writeTrain(out, t)
        }
    }

    fun read(inp: DataInputStream): CachedDayEntry? {
        if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return null
        val savedAtMs = inp.readLong()
        val count = readBoundedCount(inp, MAX_ROUTES)
        val dtReader = DateTimeReader()
        val routes = ArrayList<RouteItem>(count)
        for (i in 0 until count) {
            val dep = dtReader.read(inp)
            val arr = dtReader.read(inp)
            val delay = inp.readInt()
            val flags = inp.readUnsignedByte()
            val isCancelled = (flags and 1) != 0
            val isMuchLonger = (flags and 2) != 0
            val isMuchShorter = (flags and 4) != 0
            val overtakenBy = if ((flags and 8) != 0) {
                val ovDep = dtReader.read(inp)
                val ovArr = dtReader.read(inp)
                val numCount = readBoundedCount(inp, MAX_TRAINS_PER_ROUTE)
                val nums = ArrayList<Int>(numCount)
                for (k in 0 until numCount) nums.add(inp.readInt())
                OvertakingRoute(ovDep, ovArr, nums)
            } else {
                null
            }
            val viaStationId = if ((flags and 16) != 0) inp.readUTF() else null
            val trainCount = readBoundedCount(inp, MAX_TRAINS_PER_ROUTE)
            val trains = ArrayList<Train>(trainCount)
            for (k in 0 until trainCount) trains.add(readTrain(inp, dtReader))
            routes.add(
                RouteItem(
                    departureTime = dep,
                    arrivalTime = arr,
                    trains = trains,
                    delay = delay,
                    isCancelled = isCancelled,
                    isMuchLonger = isMuchLonger,
                    isMuchShorter = isMuchShorter,
                    overtakenBy = overtakenBy,
                    viaStationId = viaStationId,
                ).also { it.durationFlagsApplied = true },
            )
        }
        return CachedDayEntry(routes, savedAtMs)
    }

    private fun writeTrain(out: DataOutputStream, t: Train) {
        out.writeInt(t.trainNumber)
        out.writeInt(t.originStationId)
        out.writeInt(t.destinationStationId)
        writeDateTime(out, t.departureTime)
        writeDateTime(out, t.arrivalTime)
        out.writeInt(t.originPlatform)
        out.writeInt(t.destinationPlatform)
        out.writeInt(t.delay)
        val bits = (if (t.isLastStopChanged) 1 else 0) or
            (if (t.isCancelled) 2 else 0) or
            (if (t.originCancelled) 4 else 0) or
            (if (t.destinationCancelled) 8 else 0) or
            (if (t.originPlatformChanged) 16 else 0) or
            (if (t.destinationPlatformChanged) 32 else 0) or
            (if (t.lastStopStationId != null) 64 else 0) or
            (if (t.position != null) 128 else 0) or
            (if (t.carType != null) 256 else 0) or
            (if (t.composition != null) 512 else 0)
        out.writeShort(bits)
        t.lastStopStationId?.let { out.writeInt(it) }
        t.position?.let { pos ->
            out.writeInt(pos.delayMinutes)
            writeNullableInt(out, pos.currentLastStation)
            writeNullableInt(out, pos.nextStation)
        }
        t.carType?.let { out.writeUTF(it) }
        t.composition?.let { comp ->
            writeNullableInt(out, comp.cars)
            writeNullableInt(out, comp.seats)
            out.writeInt(comp.wagons.size)
            for (w in comp.wagons) {
                out.writeLong(w.id)
                out.writeInt(w.position)
                out.writeByte((if (w.accessible) 1 else 0) or (if (w.bicycle) 2 else 0))
            }
        }
        out.writeInt(t.stopStations.size)
        for (s in t.stopStations) {
            out.writeInt(s.stationId)
            writeDateTime(out, s.arrivalTime)
            writeDateTime(out, s.departureTime)
            out.writeInt(s.platform)
            out.writeByte((if (s.platformChanged) 1 else 0) or (if (s.cancelled) 2 else 0))
        }
        out.writeInt(t.routeStations.size)
        for (rs in t.routeStations) {
            out.writeInt(rs.stationId)
            out.writeUTF(rs.arrivalTime)
            out.writeInt(rs.platform)
            out.writeByte((if (rs.platformChanged) 1 else 0) or (if (rs.cancelled) 2 else 0))
        }
    }

    private fun readTrain(inp: DataInputStream, dtReader: DateTimeReader): Train {
        val trainNumber = inp.readInt()
        val originStationId = inp.readInt()
        val destinationStationId = inp.readInt()
        val departureTime = dtReader.read(inp)
        val arrivalTime = dtReader.read(inp)
        val originPlatform = inp.readInt()
        val destinationPlatform = inp.readInt()
        val delay = inp.readInt()
        val bits = inp.readUnsignedShort()
        val lastStopStationId = if ((bits and 64) != 0) inp.readInt() else null
        val position = if ((bits and 128) != 0) {
            TrainPosition(inp.readInt(), readNullableInt(inp), readNullableInt(inp))
        } else {
            null
        }
        val carType = if ((bits and 256) != 0) inp.readUTF() else null
        val composition = if ((bits and 512) != 0) {
            val cars = readNullableInt(inp)
            val seats = readNullableInt(inp)
            val wCount = readBoundedCount(inp, MAX_WAGONS)
            val wagons = ArrayList<Wagon>(wCount)
            for (i in 0 until wCount) {
                val id = inp.readLong()
                val pos = inp.readInt()
                val wb = inp.readUnsignedByte()
                wagons.add(Wagon(id, pos, (wb and 1) != 0, (wb and 2) != 0))
            }
            TrainComposition(wagons, cars, seats)
        } else {
            null
        }
        val stopCount = readBoundedCount(inp, MAX_STOPS)
        val stops = ArrayList<StopStation>(stopCount)
        for (i in 0 until stopCount) {
            val sid = inp.readInt()
            val arr = dtReader.read(inp)
            val dep = dtReader.read(inp)
            val plat = inp.readInt()
            val sb = inp.readUnsignedByte()
            stops.add(StopStation(sid, arr, dep, plat, (sb and 1) != 0, (sb and 2) != 0))
        }
        val routeCount = readBoundedCount(inp, MAX_STOPS)
        val routeStations = ArrayList<RouteStation>(routeCount)
        for (i in 0 until routeCount) {
            val sid = inp.readInt()
            val arr = inp.readUTF()
            val plat = inp.readInt()
            val rb = inp.readUnsignedByte()
            routeStations.add(RouteStation(sid, arr, plat, (rb and 1) != 0, (rb and 2) != 0))
        }
        return Train(
            trainNumber = trainNumber,
            originStationId = originStationId,
            destinationStationId = destinationStationId,
            departureTime = departureTime,
            arrivalTime = arrivalTime,
            originPlatform = originPlatform,
            destinationPlatform = destinationPlatform,
            stopStations = stops,
            routeStations = routeStations,
            lastStopStationId = lastStopStationId,
            isLastStopChanged = (bits and 1) != 0,
            isCancelled = (bits and 2) != 0,
            originCancelled = (bits and 4) != 0,
            destinationCancelled = (bits and 8) != 0,
            originPlatformChanged = (bits and 16) != 0,
            destinationPlatformChanged = (bits and 32) != 0,
            delay = delay,
            position = position,
            carType = carType,
            composition = composition,
        )
    }

    private fun writeDateTime(out: DataOutputStream, dt: LocalDateTime) {
        out.writeInt(dt.toLocalDate().toEpochDay().toInt())
        out.writeInt(dt.toLocalTime().toSecondOfDay())
        out.writeInt(dt.nano)
    }

    private fun writeNullableInt(out: DataOutputStream, v: Int?) {
        if (v == null) {
            out.writeBoolean(false)
        } else {
            out.writeBoolean(true)
            out.writeInt(v)
        }
    }

    private fun readNullableInt(inp: DataInputStream): Int? = if (inp.readBoolean()) inp.readInt() else null
}
