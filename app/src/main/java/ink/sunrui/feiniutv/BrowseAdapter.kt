package ink.sunrui.feiniutv

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import ink.sunrui.feiniutv.databinding.ItemMediaCardBinding

/** 目录浏览统一卡片模型：来自媒体库子项（MediaItem）或目录子项（Episode） */
data class BrowseCard(
    val guid: String,
    val title: String,
    val posterUrl: String = "",
    val duration: Int = 0,
    val isFolder: Boolean = false,
    val isDetailItem: Boolean = false,
    val watched: Boolean = false,
    val watchedTs: Int = 0
)

/**
 * MovieLab 风格单图 16:9 卡片适配器（3 列）：缩略图 + 白色焦点描边 + 卡下标题。
 */
class BrowseAdapter(
    private val tokenProvider: () -> String,
    private val onFocus: (BrowseCard) -> Unit = {},
    private val onClick: (BrowseCard) -> Unit
) : RecyclerView.Adapter<BrowseAdapter.CardViewHolder>() {

    private val items = mutableListOf<BrowseCard>()
    private var attachedRecyclerView: RecyclerView? = null
    private var pendingFocusPosition = -1

    fun submitList(list: List<BrowseCard>, focusPosition: Int = 0) {
        pendingFocusPosition = if (list.isEmpty() || focusPosition < 0) -1 else focusPosition.coerceIn(0, list.size - 1)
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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardViewHolder {
        val binding = ItemMediaCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return CardViewHolder(binding)
    }

    override fun onBindViewHolder(holder: CardViewHolder, position: Int) {
        holder.bind(items[position])
        if (position == pendingFocusPosition) {
            pendingFocusPosition = -1
            holder.itemView.post { holder.itemView.requestFocusFromTouch() }
        }
    }

    override fun getItemCount(): Int = items.size

    inner class CardViewHolder(
        private val binding: ItemMediaCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var current: BrowseCard? = null

        init {
            binding.cardRoot.setOnFocusChangeListener { _, hasFocus ->
                val scale = if (hasFocus) 1.03f else 1.0f
                binding.thumbFrame.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .setDuration(160)
                    .start()
                if (hasFocus) current?.let(onFocus)
            }
        }

        fun bind(card: BrowseCard) {
            current = card
            binding.cardTitle.text = card.title
            binding.cardRoot.setOnClickListener { onClick(card) }

            // 已看进度条：目录/视频卡片也展示续播位置，和详情页剧集卡保持一致
            if (!card.isFolder && !card.isDetailItem && card.watchedTs > 0 && card.duration > 0) {
                val pct = ((card.watchedTs.toDouble() / card.duration.toDouble()) * 1000)
                    .toInt().coerceIn(0, 1000)
                binding.cardProgress.progress = pct
                binding.cardProgress.visibility = View.VISIBLE
            } else {
                binding.cardProgress.visibility = View.GONE
            }

            if (card.posterUrl.isNotBlank()) {
                val token = tokenProvider()
                val model: Any = if (token.isNotBlank()) {
                    GlideUrl(
                        card.posterUrl,
                        LazyHeaders.Builder()
                            .addHeader("Authorization", token)
                            .addHeader("cookie", "mode=relay")
                            .build()
                    )
                } else {
                    card.posterUrl
                }
                // 按卡片实际显示尺寸解码，避免把 4K 原图整张读进内存导致老电视卡顿/OOM
                val dm = binding.thumbImage.resources.displayMetrics
                val targetW = binding.thumbImage.width.takeIf { it > 0 }
                    ?: (dm.widthPixels * 0.28f).toInt().coerceAtLeast(160)
                val targetH = binding.thumbImage.height.takeIf { it > 0 }
                    ?: (targetW * 9 / 16).coerceAtLeast(90)
                Glide.with(binding.thumbImage.context)
                    .load(model)
                    .override(targetW, targetH)
                    .centerCrop()
                    .placeholder(R.drawable.bg_poster_placeholder)
                    .into(binding.thumbImage)
            } else {
                Glide.with(binding.thumbImage.context).clear(binding.thumbImage)
                binding.thumbImage.setImageDrawable(null)
            }
        }
    }
}
