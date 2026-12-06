package org.jellyfin.androidtv.ui.browsing

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.preference.LibraryPreferences
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber

/**
 * Sven: the filters of one library browse screen.
 *
 * Every filter is applied by the server (Jellyfin /Items query), so paging stays fast
 * and the TV never has to load the whole library:
 *  - genres: "any of" the selected genres
 *  - tag: one tag
 *  - years: decades ("1990s") and/or single years ("1994")
 *  - minRating: minimum community rating (IMDb rating when metadata comes from OMDb)
 *  - only4k: only 4K titles
 *  - hide3d: leave out titles Jellyfin recognised as 3D
 */
@Serializable
data class LibraryFilters(
	val genres: List<String> = emptyList(),
	val tag: String? = null,
	val artist: String? = null,
	val years: List<String> = emptyList(),
	val minRating: Int? = null,
	val only4k: Boolean = false,
	val hide3d: Boolean = false,
) {
	val isActive: Boolean
		get() = genres.isNotEmpty() || tag != null || artist != null || years.isNotEmpty() || minRating != null || only4k || hide3d

	fun toggle4k() = copy(only4k = !only4k)
	fun toggle3d() = copy(hide3d = !hide3d)

	fun yearValues(): List<Int> = years.flatMap { label ->
		if (label.endsWith("s")) {
			val start = label.dropLast(1).toIntOrNull() ?: return@flatMap emptyList()
			(start..start + 9).toList()
		} else {
			listOfNotNull(label.toIntOrNull())
		}
	}.distinct().sorted()

	fun applyTo(request: GetItemsRequest): GetItemsRequest = request.copy(
		genres = genres.ifEmpty { null },
		tags = tag?.let { listOf(it) },
		artists = artist?.let { listOf(it) },
		years = yearValues().ifEmpty { null },
		minCommunityRating = minRating?.toDouble(),
		is4k = if (only4k) true else null,
		is3d = if (hide3d) false else null,
	)

	/** Short human readable summary, e.g. "Comedy, Drama · 7+ · 1990s · 4K". */
	fun describe(): String = buildList {
		if (genres.isNotEmpty()) add(genres.joinToString(", "))
		if (tag != null) add("#$tag")
		if (artist != null) add(artist)
		if (years.isNotEmpty()) add(years.joinToString(", "))
		if (minRating != null) add("$minRating+")
		if (only4k) add("4K")
		if (hide3d) add("no 3D")
	}.joinToString(" · ")

	companion object {
		private val json = Json { ignoreUnknownKeys = true }

		@JvmStatic
		fun load(preferences: LibraryPreferences): LibraryFilters {
			val text = preferences[LibraryPreferences.svenFilters]
			if (text.isBlank()) return LibraryFilters()
			return runCatching { json.decodeFromString(serializer(), text) }
				.onFailure { Timber.w(it, "LibraryFilters: could not read saved filters") }
				.getOrDefault(LibraryFilters())
		}

		/** Stores the filters in the preference cache; the caller commits. */
		@JvmStatic
		fun store(preferences: LibraryPreferences, filters: LibraryFilters) {
			preferences[LibraryPreferences.svenFilters] = json.encodeToString(serializer(), filters)
		}

		fun loadPresets(preferences: LibraryPreferences): List<FilterPreset> {
			val text = preferences[LibraryPreferences.svenFilterPresets]
			if (text.isBlank()) return emptyList()
			return runCatching { json.decodeFromString(ListSerializer(FilterPreset.serializer()), text) }
				.onFailure { Timber.w(it, "LibraryFilters: could not read saved presets") }
				.getOrDefault(emptyList())
		}

		fun storePresets(preferences: LibraryPreferences, presets: List<FilterPreset>) {
			preferences[LibraryPreferences.svenFilterPresets] =
				json.encodeToString(ListSerializer(FilterPreset.serializer()), presets)
		}
	}
}

@Serializable
data class FilterPreset(
	val name: String,
	val filters: LibraryFilters,
)
