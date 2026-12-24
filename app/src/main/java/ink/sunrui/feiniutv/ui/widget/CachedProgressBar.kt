package ink.sunrui.feiniutv.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import ink.sunrui.feiniutv.R

/**
 * 播放器进度条：
 * - 底轨：半透明白
 * - 已缓存分段：更亮的半透明白（支持多段不连续区间，用于 seek 后出现缓存空洞的情况）
 * - 当前播放进度：品牌蓝
 *
 * progress 与 cachedRanges 均为 0..1000 的千分比；cachedRanges 每项是闭区间 start..end。
 */
class CachedProgressBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackColor = 0x33FFFFFF
    private val cachedColor = 0x73FFFFFF
    private val progressColor = context.resources.getColor(R.color.brand)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
    private val cachedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cachedColor }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = progressColor }
    private val clipPath = Path()
    private val rectF = RectF()

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, MAX_VALUE)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var cachedRanges: List<IntRange> = emptyList()
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = h / 2f
        clipPath.reset()
        rectF.set(0f, 0f, w, h)
        clipPath.addRoundRect(rectF, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(0f, 0f, w, h, trackPaint)

        for (range in cachedRanges) {
            val start = range.first.coerceIn(0, MAX_VALUE)
            val end = range.last.coerceIn(start, MAX_VALUE)
            if (end > start) {
                canvas.drawRect(
                    w * start / MAX_VALUE,
                    0f,
                    w * end / MAX_VALUE,
                    h,
                    cachedPaint
                )
            }
        }

        val p = progress.coerceIn(0, MAX_VALUE)
        if (p > 0) {
            canvas.drawRect(0f, 0f, w * p / MAX_VALUE, h, progressPaint)
        }
        canvas.restore()
    }

    private companion object {
        private const val MAX_VALUE = 1000
    }
}