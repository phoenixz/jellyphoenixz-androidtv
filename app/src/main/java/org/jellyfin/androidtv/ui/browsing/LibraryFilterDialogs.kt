package org.jellyfin.androidtv.ui.browsing

import android.app.AlertDialog
import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.LibraryPreferences
import org.jellyfin.androidtv.ui.AlphaPickerView
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.artistsApi
import org.jellyfin.sdk.api.client.extensions.filterApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

/**
 * Sven: remote friendly dialogs for the library browse toolbar.
 *
 * Genre, tag and year names come from ONE request to /Items/Filters (names only, the same
 * request the Jellyfin web client uses), cached per browse screen. Lists are ListViews, which
 * only create views for visible rows, so 13000+ tags stay fast. Back (and Esc) always closes
 * a dialog, and the action buttons sit at the TOP so you never have to scroll down to them.
 */
object LibraryFilterDialogs {
	fun interface ValuesLoaded {
		fun onLoaded(genres: List<String>, tags: List<String>, years: List<Int>)
	}

	fun interface FiltersChanged {
		fun onChanged(filters: LibraryFilters)
	}

	fun interface SortChanged {
		fun onChanged(sortBy: ItemSortBy, sortOrder: SortOrder)
	}

	class SortEntry(val name: String, val sortBy: ItemSortBy, val defaultOrder: SortOrder)

	@JvmStatic
	fun loadValues(
		owner: LifecycleOwner,
		context: Context,
		api: ApiClient,
		parentId: UUID,
		includeTypes: Collection<BaseItemKind>?,
		callback: ValuesLoaded,
	) {
		owner.lifecycleScope.launch {
			runCatching {
				withContext(Dispatchers.IO) {
					api.filterApi.getQueryFiltersLegacy(
						parentId = parentId,
						includeItemTypes = includeTypes ?: emptyList(),
					).content
				}
			}.fold(
				onSuccess = { filters ->
					val genres = filters.genres.orEmpty().filter { it.isNotBlank() }
						.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
					val tags = filters.tags.orEmpty().filter { it.isNotBlank() }
						.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
					val years = filters.years.orEmpty().filter { it > 0 }.distinct().sortedDescending()
					Timber.i("LibraryFilterDialogs: %d genres, %d tags, %d years", genres.size, tags.size, years.size)
					callback.onLoaded(genres, tags, years)
				},
				onFailure = { error ->
					Timber.e(error, "LibraryFilterDialogs: failed to load filter values")
					Toast.makeText(context, R.string.msg_filter_values_failed, Toast.LENGTH_LONG).show()
				}
			)
		}
	}

	@JvmStatic
	fun pickGenres(context: Context, genres: List<String>, current: LibraryFilters, callback: FiltersChanged) =
		showMultiPicker(
			context = context,
			title = context.getString(R.string.lbl_filter_genre),
			names = genres,
			selected = current.genres.toSet(),
			withSearch = genres.size > 30,
		) { picked -> callback.onChanged(current.copy(genres = genres.filter { it in picked })) }

	@JvmStatic
	fun pickTag(context: Context, tags: List<String>, current: LibraryFilters, callback: FiltersChanged) =
		showSinglePicker(
			context = context,
			title = context.getString(R.string.lbl_filter_tag),
			allLabel = context.getString(R.string.lbl_filter_all_tags),
			names = tags,
			selected = current.tag,
			withSearch = true,
		) { picked -> callback.onChanged(current.copy(tag = picked)) }

	fun interface ArtistsLoaded {
		fun onLoaded(artists: List<String>)
	}

	/** Sven: artist names of a (music video) library, one request, names only. */
	@JvmStatic
	fun loadArtists(owner: LifecycleOwner, context: Context, api: ApiClient, parentId: UUID, callback: ArtistsLoaded) {
		owner.lifecycleScope.launch {
			runCatching {
				withContext(Dispatchers.IO) {
					api.artistsApi.getArtists(parentId = parentId, enableImages = false, enableTotalRecordCount = false).content.items
				}
			}.fold(
				onSuccess = { items ->
					val artists = items.mapNotNull { it.name?.takeIf { name -> name.isNotBlank() } }
						.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
					Timber.i("LibraryFilterDialogs: %d artists", artists.size)
					callback.onLoaded(artists)
				},
				onFailure = { error ->
					Timber.e(error, "LibraryFilterDialogs: failed to load artists")
					Toast.makeText(context, R.string.msg_filter_values_failed, Toast.LENGTH_LONG).show()
				}
			)
		}
	}

	@JvmStatic
	fun pickArtist(context: Context, artists: List<String>, current: LibraryFilters, callback: FiltersChanged) =
		showSinglePicker(
			context = context,
			title = context.getString(R.string.lbl_filter_artist),
			allLabel = context.getString(R.string.lbl_filter_all_artists),
			names = artists,
			selected = current.artist,
			withSearch = true,
		) { picked -> callback.onChanged(current.copy(artist = picked)) }

	@JvmStatic
	fun pickYears(context: Context, years: List<Int>, current: LibraryFilters, callback: FiltersChanged) {
		val decades = years.map { it - it % 10 }.distinct().sortedDescending().map { "${it}s" }
		val labels = decades + years.map { it.toString() }
		showMultiPicker(
			context = context,
			title = context.getString(R.string.lbl_filter_year),
			names = labels,
			selected = current.years.toSet(),
			withSearch = false,
		) { picked -> callback.onChanged(current.copy(years = labels.filter { it in picked })) }
	}

	@JvmStatic
	fun pickRating(context: Context, current: LibraryFilters, callback: FiltersChanged) {
		val values = listOf(5, 6, 7, 8, 9)
		showSinglePicker(
			context = context,
			title = context.getString(R.string.lbl_filter_rating),
			allLabel = context.getString(R.string.lbl_filter_any_rating),
			names = values.map { "$it+" },
			selected = current.minRating?.let { "$it+" },
			withSearch = false,
		) { picked -> callback.onChanged(current.copy(minRating = picked?.dropLast(1)?.toIntOrNull())) }
	}

	/** Two columns: sort field on the left, Ascending / Descending on the right. */
	@JvmStatic
	fun pickSort(
		context: Context,
		entries: List<SortEntry>,
		currentSortBy: ItemSortBy,
		currentOrder: SortOrder,
		callback: SortChanged,
	) {
		val density = context.resources.displayMetrics.density
		fun dp(value: Int) = (value * density).toInt()

		var sortBy = currentSortBy
		var order = currentOrder

		val root = LinearLayout(context).apply {
			orientation = LinearLayout.HORIZONTAL
			setPadding(dp(24), dp(8), dp(24), dp(8))
		}

		val fields = ListView(context).apply { choiceMode = AbsListView.CHOICE_MODE_SINGLE }
		fields.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_single_choice, entries.map { it.name })
		val directions = ListView(context).apply { choiceMode = AbsListView.CHOICE_MODE_SINGLE }
		val orders = listOf(SortOrder.ASCENDING, SortOrder.DESCENDING)
		directions.adapter = ArrayAdapter(
			context,
			android.R.layout.simple_list_item_single_choice,
			listOf(context.getString(R.string.lbl_sort_ascending), context.getString(R.string.lbl_sort_descending)),
		)

		fun refreshChecks() {
			val fieldIndex = entries.indexOfFirst { it.sortBy == sortBy }
			if (fieldIndex >= 0) fields.setItemChecked(fieldIndex, true)
			directions.setItemChecked(orders.indexOf(order), true)
		}
		refreshChecks()
		fields.setSelection(maxOf(0, entries.indexOfFirst { it.sortBy == sortBy }))

		root.addView(fields, LinearLayout.LayoutParams(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT))
		root.addView(directions, LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT))

		val dialog = AlertDialog.Builder(context)
			.setTitle(R.string.lbl_sort_by)
			.setView(root)
			.create()
		closeOnEscape(dialog)

		fields.setOnItemClickListener { _, _, position, _ ->
			val entry = entries[position]
			sortBy = entry.sortBy
			order = entry.defaultOrder
			refreshChecks()
			callback.onChanged(sortBy, order)
			directions.requestFocus()
		}
		directions.setOnItemClickListener { _, _, position, _ ->
			order = orders[position]
			refreshChecks()
			callback.onChanged(sortBy, order)
			dialog.dismiss()
		}

		dialog.setOnShowListener { fields.requestFocus() }
		dialog.show()
	}

	/** Saved filter presets: save the current filters, apply a preset, Menu key deletes one. */
	@JvmStatic
	fun showPresets(
		context: Context,
		owner: LifecycleOwner,
		preferences: LibraryPreferences,
		current: LibraryFilters,
		callback: FiltersChanged,
	) {
		val presets = LibraryFilters.loadPresets(preferences).toMutableList()
		val saveLabel = if (current.isActive) context.getString(R.string.lbl_preset_save)
		else context.getString(R.string.lbl_preset_save_disabled)
		val labels = listOf(saveLabel) + presets.map { "${it.name}   (${it.filters.describe()})" }

		val list = ListView(context)
		list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, labels)

		val hint = TextView(context).apply {
			text = context.getString(R.string.lbl_preset_hint)
			val density = context.resources.displayMetrics.density
			setPadding((24 * density).toInt(), (4 * density).toInt(), (24 * density).toInt(), 0)
		}
		val root = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			addView(hint)
			addView(list)
		}

		val dialog = AlertDialog.Builder(context)
			.setTitle(R.string.lbl_presets)
			.setView(root)
			.create()
		closeOnEscape(dialog)

		fun persist() {
			LibraryFilters.storePresets(preferences, presets)
			owner.lifecycleScope.launch { preferences.commit() }
		}

		list.setOnItemClickListener { _, _, position, _ ->
			if (position == 0) {
				if (!current.isActive) return@setOnItemClickListener
				dialog.dismiss()
				askPresetName(context, current.describe()) { name ->
					presets.removeAll { it.name == name }
					presets.add(FilterPreset(name, current))
					persist()
					Toast.makeText(context, context.getString(R.string.msg_preset_saved, name), Toast.LENGTH_SHORT).show()
				}
			} else {
				callback.onChanged(presets[position - 1].filters)
				dialog.dismiss()
			}
		}

		list.setOnKeyListener { _, keyCode, event ->
			if (keyCode != KeyEvent.KEYCODE_MENU || event.action != KeyEvent.ACTION_UP) return@setOnKeyListener false
			val position = list.selectedItemPosition
			if (position <= 0) return@setOnKeyListener true
			val preset = presets[position - 1]
			AlertDialog.Builder(context)
				.setTitle(context.getString(R.string.lbl_preset_delete, preset.name))
				.setPositiveButton(R.string.lbl_delete) { _, _ ->
					presets.remove(preset)
					persist()
					dialog.dismiss()
				}
				.setNegativeButton(R.string.btn_cancel, null)
				.show()
			true
		}

		dialog.setOnShowListener { list.requestFocus() }
		dialog.show()
	}

	/** Opens the details page (never playback) of a random title matching the current query. */
	@JvmStatic
	fun openRandom(
		owner: LifecycleOwner,
		context: Context,
		api: ApiClient,
		navigationRepository: NavigationRepository,
		query: GetItemsRequest,
	) {
		owner.lifecycleScope.launch {
			runCatching {
				withContext(Dispatchers.IO) {
					api.itemsApi.getItems(
						query.copy(
							sortBy = listOf(ItemSortBy.RANDOM),
							sortOrder = null,
							startIndex = 0,
							limit = 1,
							enableTotalRecordCount = false,
						)
					).content.items.firstOrNull()
				}
			}.fold(
				onSuccess = { item ->
					if (item == null) Toast.makeText(context, R.string.lbl_no_items, Toast.LENGTH_SHORT).show()
					else navigationRepository.navigate(Destinations.itemDetails(item.id))
				},
				onFailure = { error ->
					Timber.e(error, "LibraryFilterDialogs: random pick failed")
					Toast.makeText(context, R.string.msg_filter_values_failed, Toast.LENGTH_LONG).show()
				}
			)
		}
	}

	private fun askPresetName(context: Context, suggestion: String, onName: (String) -> Unit) {
		val input = EditText(context).apply {
			setText(suggestion)
			setSelectAllOnFocus(true)
			inputType = InputType.TYPE_CLASS_TEXT
			isSingleLine = true
		}
		val dialog = AlertDialog.Builder(context)
			.setTitle(R.string.lbl_preset_name)
			.setView(input)
			.setPositiveButton(R.string.lbl_save) { _, _ ->
				val name = input.text.toString().trim()
				if (name.isNotEmpty()) onName(name)
			}
			.setNegativeButton(R.string.btn_cancel, null)
			.create()
		closeOnEscape(dialog)
		dialog.show()
	}

	private fun closeOnEscape(dialog: AlertDialog) {
		dialog.setOnKeyListener { _, keyCode, event ->
			if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
				dialog.cancel()
				true
			} else false
		}
	}

	private class PickerViews(
		val root: LinearLayout,
		val buttonRow: LinearLayout,
		val list: ListView,
		val adapter: ArrayAdapter<String>,
		val countView: TextView,
		val search: EditText?,
		val alphaPicker: AlphaPickerView?,
	)

	private fun buildPicker(context: Context, multi: Boolean, withSearch: Boolean): PickerViews {
		val density = context.resources.displayMetrics.density
		fun dp(value: Int) = (value * density).toInt()

		val root = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(dp(24), dp(8), dp(24), dp(8))
		}
		val buttonRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
		root.addView(buttonRow)

		val search = if (withSearch) EditText(context).apply {
			hint = context.getString(R.string.lbl_filter_search)
			inputType = InputType.TYPE_CLASS_TEXT
			imeOptions = EditorInfo.IME_ACTION_DONE
			isSingleLine = true
		} else null
		search?.let { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

		val alphaPicker = if (withSearch) AlphaPickerView(context) else null
		alphaPicker?.let { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

		val countView = TextView(context).apply { setPadding(0, dp(4), 0, dp(4)) }
		root.addView(countView)

		val list = ListView(context).apply {
			choiceMode = if (multi) AbsListView.CHOICE_MODE_MULTIPLE else AbsListView.CHOICE_MODE_SINGLE
			isFastScrollEnabled = true
			itemsCanFocus = false
		}
		val adapter = ArrayAdapter<String>(
			context,
			if (multi) android.R.layout.simple_list_item_multiple_choice else android.R.layout.simple_list_item_single_choice,
			mutableListOf(),
		)
		list.adapter = adapter
		root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (withSearch) 300 else 380)))

		return PickerViews(root, buttonRow, list, adapter, countView, search, alphaPicker)
	}

	private fun wireSearch(views: PickerViews, onQuery: (String) -> Unit, onLetter: (Char) -> Unit) {
		views.search?.addTextChangedListener(object : TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
			override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
			override fun afterTextChanged(s: Editable?) = onQuery(s?.toString()?.trim().orEmpty())
		})
		views.search?.setOnEditorActionListener { _, _, _ ->
			views.list.requestFocus()
			true
		}
		views.alphaPicker?.onAlphaSelected = { letter -> onLetter(letter) }
	}

	private fun indexForLetter(names: List<String?>, letter: Char): Int =
		if (letter == '#') names.indexOfFirst { it != null && !it.first().isLetter() }
		else names.indexOfFirst { it != null && it.startsWith(letter, ignoreCase = true) }

	/** Single choice: first row clears the filter, clicking a row applies it and closes. */
	private fun showSinglePicker(
		context: Context,
		title: String,
		allLabel: String,
		names: List<String>,
		selected: String?,
		withSearch: Boolean,
		onPicked: (String?) -> Unit,
	) {
		val views = buildPicker(context, multi = false, withSearch = withSearch)
		val entries: List<String?> = listOf<String?>(null) + names
		var visible: List<String?> = entries

		fun refresh() {
			views.adapter.setNotifyOnChange(false)
			views.adapter.clear()
			views.adapter.addAll(visible.map { it ?: allLabel })
			views.adapter.notifyDataSetChanged()
			views.list.clearChoices()
			val index = visible.indexOf(selected)
			if (index >= 0) {
				views.list.setItemChecked(index, true)
				views.list.setSelection(index)
			}
			views.countView.text = context.getString(R.string.lbl_filter_count, visible.size - 1, names.size)
		}

		wireSearch(
			views,
			onQuery = { query ->
				visible = if (query.isEmpty()) entries
				else listOf<String?>(null) + names.filter { it.contains(query, ignoreCase = true) }
				refresh()
			},
			onLetter = { letter ->
				val index = indexForLetter(visible, letter)
				if (index >= 0) {
					views.list.setSelection(index)
					views.list.requestFocus()
				}
			},
		)
		refresh()

		val dialog = AlertDialog.Builder(context).setTitle(title).setView(views.root).create()
		closeOnEscape(dialog)
		views.list.setOnItemClickListener { _, _, position, _ ->
			onPicked(visible.getOrNull(position))
			dialog.dismiss()
		}
		dialog.setOnShowListener { views.list.requestFocus() }
		dialog.show()
	}

	/** Multiple choice: Apply and Clear buttons at the top, Back cancels without changes. */
	private fun showMultiPicker(
		context: Context,
		title: String,
		names: List<String>,
		selected: Set<String>,
		withSearch: Boolean,
		onPicked: (Set<String>) -> Unit,
	) {
		val views = buildPicker(context, multi = true, withSearch = withSearch)
		val picked = selected.toMutableSet()
		var visible: List<String> = names

		fun refresh() {
			views.adapter.setNotifyOnChange(false)
			views.adapter.clear()
			views.adapter.addAll(visible)
			views.adapter.notifyDataSetChanged()
			views.list.clearChoices()
			visible.forEachIndexed { index, name -> if (name in picked) views.list.setItemChecked(index, true) }
			views.countView.text = context.getString(R.string.lbl_filter_selected_count, picked.size, names.size)
		}

		wireSearch(
			views,
			onQuery = { query ->
				visible = if (query.isEmpty()) names else names.filter { it.contains(query, ignoreCase = true) }
				refresh()
			},
			onLetter = { letter ->
				val index = indexForLetter(visible, letter)
				if (index >= 0) {
					views.list.setSelection(index)
					views.list.requestFocus()
				}
			},
		)
		refresh()

		val dialog = AlertDialog.Builder(context).setTitle(title).setView(views.root).create()
		closeOnEscape(dialog)

		val apply = Button(context).apply {
			text = context.getString(R.string.lbl_filter_apply)
			setOnClickListener {
				onPicked(picked.toSet())
				dialog.dismiss()
			}
		}
		val clear = Button(context).apply {
			text = context.getString(R.string.lbl_filter_clear_selection)
			setOnClickListener {
				onPicked(emptySet())
				dialog.dismiss()
			}
		}
		views.buttonRow.addView(apply)
		views.buttonRow.addView(clear)

		views.list.setOnItemClickListener { _, _, position, _ ->
			val name = visible.getOrNull(position) ?: return@setOnItemClickListener
			if (views.list.isItemChecked(position)) picked.add(name) else picked.remove(name)
			views.countView.text = context.getString(R.string.lbl_filter_selected_count, picked.size, names.size)
		}
		dialog.setOnShowListener { views.list.requestFocus() }
		dialog.show()
	}
}
