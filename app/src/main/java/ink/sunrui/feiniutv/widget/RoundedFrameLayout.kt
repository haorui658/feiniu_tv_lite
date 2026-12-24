package ink.sunrui.feiniutv.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout
import ink.sunrui.feiniutv.R

/**
 * 统一圆角裁剪容器：把内部拼贴海报 / 缩略图裁成圆角矩形（兼容 minSdk 19）。
 * 支持 app:aspectRatio（宽/高），>0 时按宽度自动计算高度（如 16:9 = 1.7778）。
 */
class RoundedFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private var radiusPx: Float = 0f
    private var aspectRatio: Float = 0f
    private val clipPath = Path()
    private val boundsF = RectF()

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.RoundedFrameLayout)
        radiusPx = a.getDimension(R.styleable.RoundedFrameLayout_cornerRadius, 10f * resources.displayMetrics.density)
        aspectRatio = a.getFloat(R.styleable.RoundedFrameLayout_aspectRatio, 0f)
        a.recycle()
        setWillNotDraw(false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (aspectRatio > 0f) {
            val w = measuredWidth
            if (w > 0) {
                val h = (w / aspectRatio).toInt().coerceAtLeast(1)
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
                )
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val r = radiusPx.coerceAtMost(minOf(w, h) / 2f)
        boundsF.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(boundsF, r, r, Path.Direction.CW)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val save = canvas.save()
        canvas.clipPath(clipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }
}
