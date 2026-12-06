package org.jellyfin.androidtv.ui.itemdetail

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Sven: "Similar movies" / "Similar shows" for the details page.
 *
 * Two bounded server queries build the candidate pool:
 *  1. titles sharing at least one tag (max 400, best rated first)
 *  2. titles sharing at least one genre with a rating from (rating - 1.5) upward,
 *     lowest first, so the pool is centered on the rating of the source title (max 600)
 *
 * Scoring (higher is more similar):
 *  - shared tags count most, and RARE tags count much more than common ones
 *    (rarity is measured inside the candidate pool, nothing extra is loaded)
 *  - shared genres count less
 *  - a close community rating (IMDb rating when metadata comes from OMDb) scores up
 *  - the release year only gives a small penalty for big differences
 * When the source title has tags, only candidates sharing at least one tag can take the top 20.
 * Other versions of the same title (for example a 3D copy) are left out.
 */
object SimilarItemsFinder {
	private const val TAG_POOL = 400
	private const val GENRE_POOL = 600
	private const val MAX_TAGS_IN_QUERY = 40
	private const val TOP_NEEDS_TAG = 20

	private val fields = ItemRepository.itemFields + setOf(ItemFields.TAGS, ItemFields.PROVIDER_IDS)

	fun interface Loaded {
		fun onLoaded(items: List<BaseItemDto>)
	}

	private class Scored(val item: BaseItemDto, val score: Double, val sharedTags: Int)

	/** Runs [find] in the background and hands the result to [callback] on the main thread. */
	@JvmStatic
	fun load(owner: LifecycleOwner, api: ApiClient, item: BaseItemDto, max: Int, callback: Loaded) {
		owner.lifecycleScope.launch {
			runCatching {
				withContext(Dispatchers.IO) { find(api, item, max) }
			}.fold(
				onSuccess = { callback.onLoaded(it) },
				onFailure = { error ->
					Timber.e(error, "SimilarItems: failed for %s", item.name)
					callback.onLoaded(emptyList())
				}
			)
		}
	}

	suspend fun find(api: ApiClient, item: BaseItemDto, max: Int): List<BaseItemDto> {
		val type = when (item.type) {
			BaseItemKind.SERIES -> BaseItemKind.SERIES
			else -> BaseItemKind.MOVIE
		}
		val genres = item.genres.orEmpty().filter { it.isNotBlank() }
		val tags = item.tags.orEmpty().filter { it.isNotBlank() }
		val rating = item.communityRating

		val base = GetItemsRequest(
			includeItemTypes = setOf(type),
			recursive = true,
			excludeItemIds = setOf(item.id),
			fields = fields,
			enableUserData = true,
			imageTypeLimit = 1,
			enableTotalRecordCount = false,
		)

		val pool = LinkedHashMap<UUID, BaseItemDto>()

		if (tags.isNotEmpty()) {
			api.itemsApi.getItems(
				base.copy(
					tags = tags.take(MAX_TAGS_IN_QUERY),
					sortBy = setOf(ItemSortBy.COMMUNITY_RATING),
					sortOrder = setOf(SortOrder.DESCENDING),
					limit = TAG_POOL,
				)
			).content.items.forEach { pool[it.id] = it }
		}

		if (genres.isNotEmpty()) {
			api.itemsApi.getItems(
				if (rating != null) base.copy(
					genres = genres,
					minCommunityRating = (rating - 1.5).coerceAtLeast(0.0),
					sortBy = setOf(ItemSortBy.COMMUNITY_RATING),
					sortOrder = setOf(SortOrder.ASCENDING),
					limit = GENRE_POOL,
				) else base.copy(
					genres = genres,
					sortBy = setOf(ItemSortBy.COMMUNITY_RATING),
					sortOrder = setOf(SortOrder.DESCENDING),
					limit = GENRE_POOL,
				)
			).content.items.forEach { pool[it.id] = it }
		}

		Timber.i("SimilarItems: %d candidates for %s", pool.size, item.name)

		val sourceName = item.name?.trim()?.lowercase()
		val sourceTmdb = item.providerIds?.get("Tmdb")
		val sourceImdb = item.providerIds?.get("Imdb")
		val genreSet = genres.map { it.lowercase() }.toSet()
		val tagSet = tags.map { it.lowercase() }.toSet()

		val candidates = pool.values
			.filter { it.id != item.id }
			// leave out other versions of the same title (e.g. a 3D copy)
			.filterNot { sourceName != null && it.name?.trim()?.lowercase() == sourceName }
			.filterNot { sourceTmdb != null && it.providerIds?.get("Tmdb") == sourceTmdb }
			.filterNot { sourceImdb != null && it.providerIds?.get("Imdb") == sourceImdb }

		// tag rarity inside the pool: rare tags say a lot, common tags say little
		val documentFrequency = HashMap<String, Int>()
		candidates.forEach { candidate ->
			candidate.tags.orEmpty().map { it.lowercase() }.toSet().forEach { tag ->
				documentFrequency[tag] = (documentFrequency[tag] ?: 0) + 1
			}
		}
		val poolSize = candidates.size.coerceAtLeast(1)
		val maxWeight = ln(poolSize + 1.0) + 0.5
		fun tagWeight(tag: String) = ln((poolSize + 1.0) / ((documentFrequency[tag] ?: 0) + 1.0)) + 0.5

		val scored = candidates.mapNotNull { candidate ->
			val candidateGenres = candidate.genres.orEmpty().map { it.lowercase() }.toSet()
			val sharedTagList = tagSet.intersect(candidate.tags.orEmpty().map { it.lowercase() }.toSet())
			val sharedGenres = genreSet.intersect(candidateGenres).size
			if (sharedGenres == 0 && sharedTagList.size < 2) return@mapNotNull null

			var score = 0.0

			// tags: weighted by rarity, capped
			score += min(45.0, 30.0 * sharedTagList.sumOf { tagWeight(it) } / maxWeight)

			// genres: overlap ratio plus a small bonus per shared genre
			val genreUnion = (genreSet + candidateGenres).size
			if (genreUnion > 0) score += 20.0 * sharedGenres / genreUnion
			score += 3.0 * min(sharedGenres, 3)

			// rating: close ratings score up, far apart ratings score down
			val a = item.communityRating
			val b = candidate.communityRating
			if (a != null && b != null) score += 12.0 - 6.0 * abs(a - b)

			// year: only a small penalty for large differences
			val ya = item.productionYear
			val yb = candidate.productionYear
			if (ya != null && yb != null) score -= 0.1 * min(abs(ya - yb), 40)

			Scored(candidate, score, sharedTagList.size)
		}

		val byScore = compareByDescending<Scored> { it.score }.thenByDescending { it.item.communityRating ?: 0f }
		val ordered = if (tagSet.isEmpty()) {
			scored.sortedWith(byScore)
		} else {
			val withTag = scored.filter { it.sharedTags > 0 }.sortedWith(byScore)
			val top = withTag.take(TOP_NEEDS_TAG)
			top + (scored - top.toSet()).sortedWith(byScore)
		}

		return ordered.take(max).map { it.item }
	}
}
