package ink.sunrui.feiniutv

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ink.sunrui.feiniutv.databinding.ActivityBrowseBinding
import ink.sunrui.feiniutv.modules.detail.DetailActivity
import ink.sunrui.feiniutv.network.NasApiClient
import ink.sunrui.feiniutv.store.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 媒体库 / 目录内容页（MovieLab 风格 3 列 16:9 卡片）。
 *  - 媒体库根：ancestor_guid 拉子项（item/list）
 *  - 目录层级：parent_guid 拉子项（item/list）
 *  - 点击子目录继续下钻（返回栈 + 缓存）；点击视频直接播放并把同目录视频作为联播队列；
 *    Movie / TV 条目则进入原详情页
 *  - 无应用顶栏、无系统状态栏；左上悬浮返回按钮，遥控器返回键逐级回退
 */
class BrowseActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GUID = "extra_browse_guid"
        const val EXTRA_TITLE = "extra_browse_title"
        const val EXTRA_IS_LIBRARY = "extra_browse_is_library"
        private const val TAG = "BrowseActivity"
        private const val COLUMNS = 3
    }

    private data class Level(val guid: String, val title: String, val isLibrary: Boolean)
    private data class UiState(val focusPos: Int, val firstPos: Int, val offsetPx: Int)

    private lateinit var binding: ActivityBrowseBinding
    private lateinit var adapter: BrowseAdapter
    private val backStack = java.util.ArrayDeque<Level>()
    private val cache = mutableMapOf<String, List<BrowseCard>>()
    private val uiStates = mutableMapOf<String, UiState>()
    private var currentLevel: Level? = null
    private var currentCards: List<BrowseCard> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val guid = intent.getStringExtra(EXTRA_GUID).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val isLibrary = intent.getBooleanExtra(EXTRA_IS_LIBRARY, false)
        if (guid.isBlank()) {
            finish()
            return
        }

        adapter = BrowseAdapter(
            tokenProvider = { AccountStore.getToken() },
            onFocus = { card -> binding.focusTitleText.text = card.title }
        ) { card -> onCardClick(card) }

        binding.cardGrid.apply {
            layoutManager = GridLayoutManager(this@BrowseActivity, COLUMNS)
            adapter = this@BrowseActivity.adapter
            addItemDecoration(GridSpacingDecoration(dp(24), dp(20)))
        }
        binding.backChip.setOnClickListener { goBack() }
        binding.retryButton.setOnClickListener {
            currentLevel?.let { load(it, useCache = false) }
        }
        binding.focusTitleText.text = title

        load(Level(guid, title, isLibrary), useCache = false)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun load(level: Level, useCache: Boolean) {
        Log.d(TAG, "load guid=${level.guid} title=${level.title} isLibrary=${level.isLibrary} useCache=$useCache")
        currentLevel = level
        binding.focusTitleText.text = level.title
        binding.emptyText.visibility = View.GONE
        binding.retryButton.visibility = View.GONE

        val cached = if (useCache) cache[level.guid] else null
        if (cached != null) {
            binding.loadingView.visibility = View.GONE
            render(level, cached, uiStates[level.guid])
            return
        }

        binding.loadingView.visibility = View.VISIBLE
        currentCards = emptyList()
        adapter.submitList(emptyList())
        lifecycleScope.launch {
            val token = AccountStore.getToken()
            val result: Result<List<BrowseCard>> = withContext(Dispatchers.IO) {
                if (level.isLibrary) {
                    NasApiClient.fetchMediaItems(token, level.guid).map { items ->
                        items.map {
                            BrowseCard(
                                guid = it.itemGuid,
                                title = it.title,
                                posterUrl = it.posterUrl,
                                duration = it.duration,
                                isFolder = it.type == "Directory",
                                isDetailItem = it.type == "Movie" || it.type == "TV",
                                watched = it.watched,
                                watchedTs = it.watchedTs
                            )
                        }
                    }
                } else {
                    NasApiClient.fetchDirectoryItems(token, level.guid).map { items ->
                        items.map {
                            BrowseCard(
                                guid = it.guid,
                                title = it.displayTitle,
                                posterUrl = it.posterUrl,
                                duration = it.duration,
                                isFolder = it.isFolder,
                                isDetailItem = it.type == "Movie" || it.type == "TV",
                                watched = it.watched,
                                watchedTs = it.watchedTs
                            )
                        }
                    }
                }
            }
            binding.loadingView.visibility = View.GONE
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess { cards ->
                Log.i(TAG, "loaded level=${level.title} guid=${level.guid} count=${cards.size}")
                cache[level.guid] = cards
                render(level, cards, uiStates[level.guid])
            }.onFailure { err ->
                Log.w(TAG, "load failed level=${level.title} guid=${level.guid}: ${err.message}")
                showLoadError(err.message)
            }
        }
    }

    private fun showLoadError(detail: String?) {
        currentCards = emptyList()
        adapter.submitList(emptyList())
        val msg = detail?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        binding.emptyText.text = if (msg.isBlank()) {
            "加载失败，请检查网络后重试"
        } else {
            "加载失败：${if (msg.length > 70) msg.substring(0, 68) + "…" else msg}"
        }
        binding.emptyText.visibility = View.VISIBLE
        binding.retryButton.visibility = View.VISIBLE
        binding.retryButton.requestFocus()
    }

    private fun render(level: Level, cards: List<BrowseCard>, state: UiState?) {
        currentCards = cards
        binding.emptyText.visibility = View.GONE
        binding.retryButton.visibility = View.GONE
        if (cards.isEmpty()) {
            binding.emptyText.text = "该目录暂无内容"
            binding.emptyText.visibility = View.VISIBLE
            adapter.submitList(emptyList())
            return
        }
        // 返回目录时由这里恢复焦点与滚动位置，避免每次都跳回第一张卡片
        adapter.submitList(cards, if (state != null) -1 else 0)
        binding.cardGrid.post {
            if (state != null) {
                val lm = binding.cardGrid.layoutManager as? GridLayoutManager
                lm?.scrollToPositionWithOffset(state.firstPos, state.offsetPx)
            }
            binding.cardGrid.post {
                val targetPos = state?.focusPos ?: 0
                val vh = binding.cardGrid.findViewHolderForAdapterPosition(targetPos)
                    ?: binding.cardGrid.findViewHolderForAdapterPosition(state?.firstPos ?: 0)
                if (vh != null) {
                    vh.itemView.requestFocus()
                } else {
                    binding.cardGrid.requestFocus()
                }
            }
        }
    }

    /** 记录当前层的焦点卡片与滚动位置，子目录返回时恢复。 */
    private fun saveCurrentUiState() {
        val level = currentLevel ?: return
        val lm = binding.cardGrid.layoutManager as? GridLayoutManager ?: return
        val firstPos = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val firstView = lm.findViewByPosition(firstPos)
        val offset = if (firstView != null) firstView.top - binding.cardGrid.paddingTop else 0
        val focusPos = findGridPosition(currentFocus).let {
            if (it >= 0) it else firstPos
        }
        uiStates[level.guid] = UiState(focusPos, firstPos, offset)
    }

    private fun findGridPosition(view: View?): Int {
        var v = view
        while (v != null) {
            if (v.parent === binding.cardGrid) {
                return binding.cardGrid.getChildAdapterPosition(v)
            }
            v = v.parent as? View
        }
        return -1
    }

    private fun onCardClick(card: BrowseCard) {
        Log.d(TAG, "onCardClick title=${card.title} folder=${card.isFolder} detail=${card.isDetailItem} stack=${backStack.size} current=${currentLevel?.title}")
        when {
            card.isFolder -> {
                saveCurrentUiState()
                val level = currentLevel ?: return
                backStack.push(level)
                load(Level(card.guid, card.title, isLibrary = false), useCache = false)
            }
            card.isDetailItem -> {
                val intent = Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_ITEM_GUID, card.guid)
                    putExtra(DetailActivity.EXTRA_ITEM_TITLE, card.title)
                }
                startActivity(intent)
            }
            else -> {
                val siblings = currentCards.filter { !it.isFolder && !it.isDetailItem }
                val idx = siblings.indexOfFirst { it.guid == card.guid }.coerceAtLeast(0)
                val startMs = if (card.watched) 0L else card.watchedTs.toLong() * 1000L
                val intent = Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_TITLE, card.title)
                    putExtra(PlayerActivity.EXTRA_TOKEN, AccountStore.getToken())
                    putExtra(PlayerActivity.EXTRA_ITEM_GUID, card.guid)
                    putExtra(PlayerActivity.EXTRA_START_POSITION_MS, startMs)
                    if (siblings.isNotEmpty()) {
                        putStringArrayListExtra(
                            PlayerActivity.EXTRA_EPISODE_GUIDS,
                            ArrayList(siblings.map { it.guid })
                        )
                        putStringArrayListExtra(
                            PlayerActivity.EXTRA_EPISODE_TITLES,
                            ArrayList(siblings.map { it.title })
                        )
                        putExtra(
                            PlayerActivity.EXTRA_EPISODE_WATCHED_MS,
                            siblings.map {
                                if (it.watched) 0L else it.watchedTs.toLong() * 1000L
                            }.toLongArray()
                        )
                        putExtra(PlayerActivity.EXTRA_EPISODE_INDEX, idx)
                    }
                }
                startActivity(intent)
            }
        }
    }

    private fun goBack() {
        Log.d(TAG, "goBack stack=${backStack.size} current=${currentLevel?.title}")
        if (!backStack.isEmpty()) {
            val prev = backStack.pop()
            load(prev, useCache = true)
        } else {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        goBack()
    }

    /** 3 列网格间距：右 24dp（paddingEnd 已相应扣除）、下 20dp */
    private class GridSpacingDecoration(
        private val hSpace: Int,
        private val vSpace: Int
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            outRect.right = hSpace
            outRect.bottom = vSpace
        }
    }
}
