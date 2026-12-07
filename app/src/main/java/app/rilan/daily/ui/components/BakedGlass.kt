package app.rilan.daily.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import app.rilan.daily.ui.theme.RilanColors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 玻璃卡 / 天气大气的「静态装饰」烘焙。
 *
 * 为什么要有这一层：一张玻璃卡每帧要画 5 层整卡大小的渐变——
 * 竖向填充、左上冷光（径向，半径约 0.86 卡宽）、右下暖光（径向，0.7 卡宽）、
 * 斜向反光、底部内阴影。卡片里的列表一滚动，这些层就必须跟着每帧重画
 * （静态图层只是省掉「重录」，省不掉 GPU 的逐像素填充）。在 2.9MP、120Hz
 * 的屏幕上，光这几层就有 ~1.4 Gpx/s 的填充量，且两个大径向渐变每像素都要
 * 算距离，fill-rate 很容易被打满——表现就是「内容不多，但往下滑一顿一顿的」。
 *
 * 做法：首次绘制时把纯渐变层用软件 Canvas 画进一张半分辨率位图，之后每帧
 * 只贴一张图（一次纹理填充）。这些层全是 source-over 合成，满足结合律，
 * 先烘到透明位图再叠到背景上，与逐层直接画在屏幕上的结果一致。
 *
 * 刻意**不**烘焙的东西：
 * - 颗粒噪点（96px 噪点平铺）：半分辨率会把它放大成糊块，仍在 Compose 里按
 *   全分辨率画一层；
 * - 1dp 顶部高光线与双层描边：细线必须保持清晰，烘焙会变虚。
 *
 * 小卡片（例如 56dp 的悬浮导航）不烘焙：面积小，逐层画的成本本来就不高，
 * 保持原来的逐层路径可以做到像素级不变。
 */
/**
 * 壁纸压暗层的色标（单一来源：烘焙与降级路径共用）。
 */
internal val BackdropScrimStops = listOf(
    0f to Color(0xA6070A14),
    0.18f to Color(0x66070A14),
    0.52f to Color(0x3D070A14),
    0.76f to Color(0x990A0C18),
    1f to Color(0xE6070912),
)

/** 照片上再压的一层极淡夜色，原为 0x14070A18。 */
internal val BackdropTint = Color(0x14070A18)

internal object BakedGlass {

    /** 烘焙倍率。0.5 对纯渐变完全够用，横向/纵向都是 2 倍双线性放大。 */
    private const val SCALE = 0.5f

    /** 位图缓存上限（字节）。首页四张卡同尺寸只占一张；平板/横屏也够放 2~3 张大卡。 */
    private const val MAX_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            value.width * value.height * 4
    }

    /**
     * 玻璃卡装饰层。坐标系与 [GlassCard] 完全一致，只是整体乘了 [SCALE]。
     */
    fun card(size: IntSize, strong: Boolean, sheen: Float): ImageBitmap {
        val key = "card:${size.width}x${size.height}:$strong:${(sheen * 100f).roundToInt()}"
        cache.get(key)?.let { return it }

        val bitmap = newBitmap(size)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        val topFill = (if (strong) {
            RilanColors.SurfaceRaised.copy(alpha = 0.54f)
        } else {
            RilanColors.SurfaceRaised.copy(alpha = 0.46f)
        }).toArgb()
        val deepMid = RilanColors.Deep.copy(alpha = if (strong) 0.58f else 0.65f).toArgb()
        val bottomFill = (if (strong) {
            RilanColors.Ink.copy(alpha = 0.70f)
        } else {
            RilanColors.Ink.copy(alpha = 0.76f)
        }).toArgb()

        // 1. 竖向填充
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(topFill, deepMid, bottomFill),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        // 2. 左上冷光（月光蓝）
        paint.shader = RadialGradient(
            w * 0.08f, 0f, w * 0.86f,
            RilanColors.Moon.copy(alpha = 0.11f).toArgb(),
            Color.Transparent.toArgb(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(w * 0.08f, 0f, w * 0.86f, paint)

        // 3. 右下暖光（地平线杏桃）
        paint.shader = RadialGradient(
            w * 0.98f, h, w * 0.7f,
            RilanColors.Dawn.copy(alpha = 0.07f).toArgb(),
            Color.Transparent.toArgb(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(w * 0.98f, h, w * 0.7f, paint)

        // 4. 斜向反光
        val sheenX = w * (sheen.coerceIn(0f, 1f) * 1.15f - 0.1f)
        paint.shader = LinearGradient(
            sheenX, 0f, sheenX + w * 0.46f, h,
            intArrayOf(
                Color.Transparent.toArgb(),
                Color.White.copy(alpha = 0.055f).toArgb(),
                Color.White.copy(alpha = 0.016f).toArgb(),
                Color.Transparent.toArgb(),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        // 5. 底部内阴影
        paint.shader = LinearGradient(
            0f, h * 0.93f, 0f, h,
            intArrayOf(
                Color.Transparent.toArgb(),
                Color.Black.copy(alpha = 0.06f).toArgb(),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h * 0.93f, w, h, paint)

        return publish(key, bitmap)
    }

    /**
     * 天气卡的整屏大气光：两团大径向渐变。同样烘焙成半分辨率。
     */
    fun atmosphere(size: IntSize, accent: Color): ImageBitmap {
        val key = "atm:${size.width}x${size.height}:${accent.toArgb()}"
        cache.get(key)?.let { return it }

        val bitmap = newBitmap(size)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        val coolX = w * 0.82f
        val coolY = h * 0.10f
        val coolR = w * 0.78f
        paint.shader = RadialGradient(
            coolX, coolY, coolR,
            accent.copy(alpha = 0.16f).toArgb(),
            Color.Transparent.toArgb(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(coolX, coolY, coolR, paint)

        val warmX = w * 0.02f
        val warmY = h * 0.92f
        val warmR = w * 0.66f
        paint.shader = RadialGradient(
            warmX, warmY, warmR,
            RilanColors.Dawn.copy(alpha = 0.07f).toArgb(),
            Color.Transparent.toArgb(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(warmX, warmY, warmR, paint)

        return publish(key, bitmap)
    }


    /**
     * 壁纸上的夜色压暗：5 段竖向 scrim + 一层极淡的夜色。原来这两层是两次
     * 全屏半透明填充，合并成一张半分辨率贴图后每帧只贴一次。
     */
    fun backdropScrim(size: IntSize): ImageBitmap {
        val key = "scrim:${size.width}x${size.height}"
        cache.get(key)?.let { return it }

        val bitmap = newBitmap(size)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        val positions = BackdropScrimStops.map { it.first }.toFloatArray()
        val colors = BackdropScrimStops.map { it.second.toArgb() }.toIntArray()
        paint.shader = LinearGradient(0f, 0f, 0f, h, colors, positions, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)

        paint.shader = null
        paint.color = BackdropTint.toArgb()
        canvas.drawRect(0f, 0f, w, h, paint)

        // 四角压暗一起烘进来：它也是整屏一层横向渐变，合并后不再单独画。
        paint.shader = LinearGradient(
            0f, 0f, w, 0f,
            intArrayOf(
                Color(0x5C070912).toArgb(),
                Color.Transparent.toArgb(),
                Color.Transparent.toArgb(),
                Color(0x4D070912).toArgb(),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        return publish(key, bitmap)
    }

    private fun newBitmap(size: IntSize): Bitmap {
        val w = max(1, (size.width * SCALE).roundToInt())
        val h = max(1, (size.height * SCALE).roundToInt())
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun publish(key: String, bitmap: Bitmap): ImageBitmap {
        val image = bitmap.asImageBitmap()
        cache.put(key, image)
        return image
    }
}
