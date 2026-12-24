package ink.sunrui.feiniutv.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * MovieLab 风格拼贴竖条：上半 62% 显示封面，下半 38% 显示封面下半段的镜像倒影，
 * 叠加自 52% 高度起的深蓝黑渐隐，右侧带 1px 分隔线。
 */
class PosterSliceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var bitmap: Bitmap? = null
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val reflectionPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 107 }
    private val fadePaint = Paint(Paint.DITHER_FLAG)
    private val linePaint = Paint().apply { color = Color.parseColor("#59000000"); strokeWidth = 1.5f }
    private val dst = RectF()
    private val src = Rect()
    private var fadeShader: LinearGradient? = null
    private var fadeTop = 0f

    fun setBitmap(bmp: Bitmap?) {
        bitmap = bmp
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fadeTop = h * 0.52f
        fadeShader = LinearGradient(
            0f, fadeTop, 0f, h.toFloat(),
            Color.parseColor("#000D152C"), Color.parseColor("#F20D152C"),
            Shader.TileMode.CLAMP
        )
        fadePaint.shader = fadeShader
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawColor(Color.parseColor("#FF0F1730"))

        val bmp = bitmap
        val topH = h * 0.62f
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            // 上部：centerCrop（对齐顶部）到 [0, 0..topH]
            centerCropSrc(bmp, w, topH, fromBottom = false)
            dst.set(0f, 0f, w, topH)
            canvas.drawBitmap(bmp, src, dst, bitmapPaint)

            // 下部倒影：垂直翻转绘制 centerCrop（对齐底部）到 [topH..h]
            val save = canvas.save()
            canvas.translate(0f, topH + h)
            canvas.scale(1f, -1f)
            centerCropSrc(bmp, w, h - topH, fromBottom = true)
            dst.set(0f, topH, w, h)
            canvas.drawBitmap(bmp, src, dst, reflectionPaint)
            canvas.restoreToCount(save)
        }

        // 渐隐
        val shader = fadeShader
        if (shader != null) {
            canvas.drawRect(0f, fadeTop, w, h, fadePaint)
        }
        // 右侧分隔线
        canvas.drawRect(w - linePaint.strokeWidth, 0f, w, h, linePaint)
    }

    private fun centerCropSrc(bmp: Bitmap, dstW: Float, dstH: Float, fromBottom: Boolean) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f || dstW <= 0f || dstH <= 0f) {
            src.set(0, 0, bmp.width, bmp.height)
            return
        }
        val scale = maxOf(dstW / bw, dstH / bh)
        val cropW = (dstW / scale).toInt().coerceIn(1, bmp.width)
        val cropH = (dstH / scale).toInt().coerceIn(1, bmp.height)
        val left = ((bmp.width - cropW) / 2).coerceAtLeast(0)
        val top = if (fromBottom) (bmp.height - cropH).coerceAtLeast(0) else 0
        src.set(left, top, left + cropW, top + cropH)
    }
}
