package org.jellyfin.androidtv.ui.search

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.compose.ui.platform.ComposeView
import androidx.fragment.app.Fragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.FocusHighlight
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.VerticalGridPresenter
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.service.BackgroundService
import org.jellyfin.androidtv.ui.itemhandling.BaseItemDtoBaseRowItem
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.presentation.CardPresenter
import org.jellyfin.androidtv.ui.shared.toolbar.MainToolbar
import org.jellyfin.androidtv.ui.shared.toolbar.MainToolbarActiveButton
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.personsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Sven: Netflix style search.
 * Left (about 22%): the query, a remote friendly keyboard and two switches (actors, music videos and karaoke).
 * Right (about 78%): a 2D results grid that scrolls down and loads 50 results at a time.
 * Results update half a second after the last key press.
 */
class GridSearchFragment : Fragment() {
	companion object {
		const val EXTRA_QUERY = "query"
		private const val PAGE_SIZE = 50
		private const val DEBOUNCE_MS = 500L
		private val KEYS = ('A'..'Z').map { it.toString() } + ('1'..'9').map { it.toString() } + "0"
	}

	private val api by inject<ApiClient>()
	private val navigationRepository by inject<NavigationRepository>()
	private val backgroundService by inject<BackgroundService>()

	private val handler = Handler(Looper.getMainLooper())
	private var query = ""
	private lateinit var queryView: TextView
	private lateinit var statusView: TextView
	private lateinit var actorsSwitch: Switch
	private lateinit var musicSwitch: Switch
	private lateinit var gridViewHolder: VerticalGridPresenter.ViewHolder
	private val gridAdapter = ArrayObjectAdapter(CardPresenter())

	private var searchJob: Job? = null
	private var nextStart = 0
	private var hasMore = false
	private var loadingMore = false
	private var generation = 0

	override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
		val context = requireContext()
		val density = resources.displayMetrics.density
		fun dp(value: Int) = (value * density).toInt()

		val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

		// top toolbar, same as the other main screens
		root.addView(ComposeView(context).apply { setContent { MainToolbar(MainToolbarActiveButton.Search) } })

		val body = LinearLayout(context).apply {
			orientation = LinearLayout.HORIZONTAL
			setPadding(dp(32), dp(8), dp(24), 0)
		}
		root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

		// ---- left: query, keyboard, switches ----
		val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
		body.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 22f))

		queryView = TextView(context).apply {
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
			setTextColor(Color.WHITE)
			maxLines = 1
			setPadding(dp(4), dp(4), dp(4), dp(8))
		}
		left.addView(queryView)

		val keyboard = GridLayout(context).apply { columnCount = 6 }
		fun key(label: String, span: Int = 1, onClick: () -> Unit) {
			val button = Button(context, null, 0, R.style.Button_Icon).apply {
				text = label
				isAllCaps = false
				setTextColor(Color.WHITE)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
				minWidth = 0
				minimumWidth = 0
				minHeight = dp(34)
				minimumHeight = dp(34)
				setPadding(0, 0, 0, 0)
				setOnClickListener { onClick() }
			}
			val params = GridLayout.LayoutParams(
				GridLayout.spec(GridLayout.UNDEFINED),
				GridLayout.spec(GridLayout.UNDEFINED, span, 1f),
			).apply {
				width = 0
				setMargins(dp(1), dp(1), dp(1), dp(1))
			}
			keyboard.addView(button, params)
		}
		KEYS.forEach { letter -> key(letter) { type(letter.lowercase()) } }
		key(getString(R.string.lbl_search_space), 3) { type(" ") }
		key("⌫", 2) { backspace() }
		key("✕", 1) { setQuery("") }
		left.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

		fun toggle(label: Int) = Switch(context).apply {
			text = getString(label)
			setTextColor(Color.WHITE)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
			setPadding(dp(4), dp(10), dp(4), dp(4))
			setOnCheckedChangeListener { _, _ -> search(immediate = true) }
		}
		actorsSwitch = toggle(R.string.lbl_search_actors)
		musicSwitch = toggle(R.string.lbl_search_music_videos)
		left.addView(actorsSwitch)
		left.addView(musicSwitch)

		// ---- right: status and results grid ----
		val right = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(dp(24), 0, 0, 0)
		}
		body.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 78f))

		statusView = TextView(context).apply {
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
			setTextColor(Color.LTGRAY)
			text = getString(R.string.lbl_search_min_letters)
		}
		right.addView(statusView)

		val gridContainer = FrameLayout(context)
		right.addView(gridContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

		// as many default size cards (100 dp + spacing) as fit in the right panel
		val rightWidthDp = resources.displayMetrics.widthPixels / density * 0.78f - 56
		val columns = (rightWidthDp / 116f).toInt().coerceAtLeast(3)
		val presenter = VerticalGridPresenter(FocusHighlight.ZOOM_FACTOR_MEDIUM, false).apply {
			setNumberOfColumns(columns)
			setShadowEnabled(false)
			onItemViewClickedListener = OnItemViewClickedListener { _, item, _, _ ->
				val baseItem = (item as? BaseItemDtoBaseRowItem)?.baseItem ?: return@OnItemViewClickedListener
				navigationRepository.navigate(Destinations.itemDetails(baseItem.id))
			}
			onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, _ ->
				val baseItem = (item as? BaseItemDtoBaseRowItem)?.baseItem ?: return@OnItemViewSelectedListener
				backgroundService.setBackground(baseItem)
				// load the next page when the focus gets close to the end
				val index = gridAdapter.indexOf(item)
				if (hasMore && !loadingMore && index >= gridAdapter.size() - columns * 2) loadMore()
			}
		}
		gridViewHolder = presenter.onCreateViewHolder(gridContainer) as VerticalGridPresenter.ViewHolder
		gridViewHolder.gridView.setPadding(dp(8), dp(12), dp(8), dp(12))
		gridContainer.addView(gridViewHolder.view)
		presenter.onBindViewHolder(gridViewHolder, gridAdapter)

		// typing on a hardware keyboard also works
		root.isFocusableInTouchMode = false
		root.setOnKeyListener { _, keyCode, event ->
			if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
			val char = event.unicodeChar
			when {
				keyCode == KeyEvent.KEYCODE_DEL -> { backspace(); true }
				char != 0 && (Character.isLetterOrDigit(char) || char == ' '.code) -> { type(char.toChar().lowercase()); true }
				else -> false
			}
		}

		return root
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
		super.onViewCreated(view, savedInstanceState)
		setQuery(arguments?.getString(EXTRA_QUERY).orEmpty())
		view.post { (view as? ViewGroup)?.let { focusFirstKey(it) } }
	}

	private fun focusFirstKey(group: ViewGroup): Boolean {
		for (i in 0 until group.childCount) {
			val child = group.getChildAt(i)
			if (child is Button) return child.requestFocus()
			if (child is ViewGroup && child !is ComposeView && focusFirstKey(child)) return true
		}
		return false
	}

	private fun type(text: String) = setQuery(query + text)
	private fun backspace() = setQuery(query.dropLast(1))

	private fun setQuery(value: String) {
		query = value
		queryView.text = if (value.isEmpty()) getString(R.string.lbl_search_prompt) else "$value▏"
		queryView.alpha = if (value.isEmpty()) 0.5f else 1f
		search(immediate = false)
	}

	private fun search(immediate: Boolean) {
		handler.removeCallbacksAndMessages(null)
		handler.postDelayed({ startSearch() }, if (immediate) 0 else DEBOUNCE_MS)
	}

	private fun startSearch() {
		val term = query.trim()
		generation++
		searchJob?.cancel()
		gridAdapter.clear()
		nextStart = 0
		hasMore = false
		loadingMore = false
		if (term.length < 2) {
			statusView.text = getString(R.string.lbl_search_min_letters)
			return
		}
		statusView.text = getString(R.string.lbl_search_searching)
		val myGeneration = generation
		val withActors = actorsSwitch.isChecked
		searchJob = viewLifecycleOwner.lifecycleScope.launch {
			val people = if (!withActors) emptyList() else runCatching {
				withContext(Dispatchers.IO) {
					api.personsApi.getPersons(searchTerm = term, limit = PAGE_SIZE).content.items
				}
			}.getOrElse { Timber.w(it, "Search: persons failed"); emptyList() }
			if (myGeneration != generation) return@launch
			gridAdapter.addAll(gridAdapter.size(), people.map { BaseItemDtoBaseRowItem(it) })
			loadPage(term, myGeneration)
		}
	}

	private fun loadMore() {
		val term = query.trim()
		if (term.length < 2) return
		val myGeneration = generation
		searchJob = viewLifecycleOwner.lifecycleScope.launch { loadPage(term, myGeneration) }
	}

	private suspend fun loadPage(term: String, myGeneration: Int) {
		loadingMore = true
		val types = buildSet {
			add(BaseItemKind.MOVIE)
			add(BaseItemKind.SERIES)
			if (musicSwitch.isChecked) add(BaseItemKind.MUSIC_VIDEO)
		}
		val result = runCatching {
			withContext(Dispatchers.IO) {
				api.itemsApi.getItems(
					GetItemsRequest(
						searchTerm = term,
						includeItemTypes = types,
						recursive = true,
						startIndex = nextStart,
						limit = PAGE_SIZE,
						fields = setOf(ItemFields.PRIMARY_IMAGE_ASPECT_RATIO),
						enableTotalRecordCount = true,
						imageTypeLimit = 1,
					)
				).content
			}
		}.getOrElse {
			Timber.w(it, "Search: items failed")
			if (myGeneration == generation) statusView.text = getString(R.string.lbl_search_failed)
			loadingMore = false
			return
		}
		if (myGeneration != generation) return
		gridAdapter.addAll(gridAdapter.size(), result.items.map { BaseItemDtoBaseRowItem(it) })
		nextStart += result.items.size
		hasMore = nextStart < result.totalRecordCount && result.items.isNotEmpty()
		loadingMore = false
		statusView.text = if (gridAdapter.size() == 0) getString(R.string.lbl_search_none)
		else getString(R.string.lbl_search_count, result.totalRecordCount)
	}

	override fun onDestroyView() {
		handler.removeCallbacksAndMessages(null)
		super.onDestroyView()
	}
}

