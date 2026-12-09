package com.betterrail.data.stations

import androidx.collection.MutableIntSet
import androidx.compose.runtime.Stable
import com.betterrail.generated.generatedStations
import javax.inject.Inject
import javax.inject.Singleton

@Stable
@Singleton
class StationsRepository @Inject constructor() {

    /** Compile-time generated station list: zero asset IO and zero JSON parsing on cold start. */
    val stations: List<Station> get() = generatedStations

    /** A station can outlive its entry in the list (old favorites, recent searches), so lookups are nullable. */
    operator fun get(id: String?): Station? = id?.let(byId::get)

    /** Zero-allocation station existence check for integer API station IDs. */
    fun containsId(id: Int): Boolean = knownIntIds.contains(id)

    fun search(query: String): List<Station> = if (query.isEmpty()) emptyList() else searchIndex.search(query)

    /** Builds the fuzzy search index ahead of the first keystroke (called off the main thread after first frame). */
    fun warmSearch() {
        searchIndex
    }

    private companion object {
        val byId: HashMap<String, Station> by lazy {
            HashMap<String, Station>(generatedStations.size * 2).apply {
                for (s in generatedStations) put(s.id, s)
            }
        }

        val knownIntIds: MutableIntSet by lazy {
            MutableIntSet(generatedStations.size).apply {
                for (s in generatedStations) s.id.toIntOrNull()?.let(::add)
            }
        }

        val searchIndex: StationSearch by lazy { StationSearch(generatedStations) }
    }
}
