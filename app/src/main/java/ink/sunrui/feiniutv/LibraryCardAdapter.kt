package ink.sunrui.feiniutv

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import ink.sunrui.feiniutv.databinding.ItemLibraryCardBinding
import ink.sunrui.feiniutv.widget.PosterSliceView

/**
 * MovieLab 风格媒体库卡片适配器（3 列 16:9 大卡片）：
 *   - 每张卡片由库内 4~5 张封面竖条拼贴 + 下部镜像倒影 + 深蓝黑渐隐组成
 *   - 焦点：白色圆角描边 + 轻微放大，并回传 [onFocus] 更新左下焦点大标题
 */
class LibraryCardAdapter(
    private val tokenProvider: () -> String,
    private val onFocus: (MediaLibrary) -> Unit = {},
    private val onClick: (MediaLibrary) -> Unit
) : RecyclerView.Adapter<LibraryCardAdapter.LibraryViewHolder>() {

    private val items = mutableListOf<MediaLibrary>()
    private var attachedRecyclerView: RecyclerView? = null
    private var pendingFocusPosition = -1

    private class SliceHolder {
        var url: String? = null
        var target: CustomTarget<Bitmap>? = null
    }

    fun submitList(list: List<MediaLibrary>, focusPosition: Int = 0) {
        // 缓存先渲染、网络刷新回来列表一致时不重复 notify，避免卡片闪烁和焦点丢失
        if (items == list) return
        val safePos = if (list.isEmpty()) -1 else focusPosition.coerceIn(0, list.size - 1)
        pendingFocusPosition = safePos
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
        attachedRecyclerView?.post { tryFocusPending() }
    }

    private fun tryFocusPending() {
        val pos = pendingFocusPosition
        if (pos < 0) return
        val vh = attachedRecyclerView?.findViewHolderForAdapterPosition(pos)
        if (vh != null) {
            vh.itemView.requestFocusFromTouch()
            pendingFocusPosition = -1
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (attachedRecyclerView === recyclerView) attachedRecyclerView = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LibraryViewHolder {
        val binding = ItemLibraryCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return LibraryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: LibraryViewHolder, position: Int) {
        holder.bind(items[position])
        if (position == pendingFocusPosition) {
            pendingFocusPosition = -1
            holder.itemView.post { holder.itemView.requestFocusFromTouch() }
        }
    }

    override fun getItemCount(): Int = items.size

    inner class LibraryViewHolder(
        private val binding: ItemLibraryCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var currentLib: MediaLibrary? = null

        init {
            binding.cardRoot.setOnFocusChangeListener { _, hasFocus ->
                val scale = if (hasFocus) 1.03f else 1.0f
                binding.cardFrame.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .setDuration(160)
                    .start()
                if (hasFocus) currentLib?.let(onFocus)
            }
        }

        fun bind(lib: MediaLibrary) {
            currentLib = lib
            binding.cardName.text = lib.name
            binding.cardRoot.setOnClickListener { onClick(lib) }

            val posters = lib.posters.take(5)
            val token = tokenProvider()
            val count = posters.size.coerceAtLeast(1)
            ensureSliceCount(count)
            if (posters.isEmpty()) {
                val slice = binding.sliceStrip.getChildAt(0) as PosterSliceView
                cancelSlice(slice)
                slice.setBitmap(null)
                return
            }
            posters.forEachIndexed { index, url ->
                val slice = binding.sliceStrip.getChildAt(index) as PosterSliceView
                loadSlice(slice, url, token)
            }
        }

        private fun ensureSliceCount(count: Int) {
            // 复用已创建的切片 View，避免每次 bind 都 remove/add 造成抖动
            while (binding.sliceStrip.childCount > count) {
                val child = binding.sliceStrip.getChildAt(binding.sliceStrip.childCount - 1)
                if (child is PosterSliceView) cancelSlice(child)
                binding.sliceStrip.removeViewAt(binding.sliceStrip.childCount - 1)
            }
            while (binding.sliceStrip.childCount < count) {
                binding.sliceStrip.addView(newSliceView(), weightParams())
            }
        }

        private fun newSliceView(): PosterSliceView =
            PosterSliceView(binding.root.context)

        private fun weightParams(): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                gravity = Gravity.CENTER
            }

        private fun cancelSlice(slice: PosterSliceView) {
            val holder = slice.tag as? SliceHolder ?: return
            holder.url = null
            holder.target?.let { Glide.with(slice).clear(it) }
            holder.target = null
        }

        private fun loadSlice(slice: PosterSliceView, url: String, token: String) {
            val holder = (slice.tag as? SliceHolder) ?: SliceHolder().also { slice.tag = it }
            holder.target?.let { Glide.with(slice).clear(it) }
            holder.url = url

            val model: Any = if (token.isNotBlank()) {
                GlideUrl(
                    url,
                    LazyHeaders.Builder()
                        .addHeader("Authorization", token)
                        .addHeader("cookie", "mode=relay")
                        .build()
                )
            } else {
                url
            }
            val dm = binding.root.resources.displayMetrics
            val stripW = binding.sliceStrip.width.takeIf { it > 0 } ?: (dm.widthPixels / 3)
            val stripH = binding.sliceStrip.height.takeIf { it > 0 } ?: (stripW * 9 / 16)
            val perSliceW = (stripW / binding.sliceStrip.childCount.coerceAtLeast(1)).coerceAtLeast(1)
            val perSliceH = stripH.coerceAtLeast(1)

            val target = object : CustomTarget<Bitmap>(perSliceW, perSliceH) {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    if (holder.url == url && holder.target === this) {
                        slice.setBitmap(resource)
                    }
                }

                override fun onLoadCleared(placeholder: Drawable?) {
                    if (holder.target === this) slice.setBitmap(null)
                }
            }
            holder.target = target
            // 按显示尺寸解码，长海报/4K 底图不再整张读进内存
            Glide.with(slice)
                .asBitmap()
                .load(model)
                .override(perSliceW, perSliceH)
                .dontAnimate()
                .into(target)
        }
    }
}
