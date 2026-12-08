package app.rilan.daily.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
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
import kotlin.random.Random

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
 * - 1dp 顶部高光线与双层描边：细线必须保持清晰，烘焙会变虚。
 *
 * 小卡片（例如 56dp 的悬浮导航）不烘焙：面积小，逐层画的成本本来就不高，
 * 保持原来的逐层路径可以做到像素级不变。
 *
 * 颗粒（96px 噪点平铺）从 1.9.4 起**烘进**卡皮与整屏背景：它是一层和面积等大的
 * 全屏填充，不烘的话每帧要为它多付 2.5Mpx（卡内）+ 2.9Mpx（整屏）的带宽。
 * 半分辨率下每个噪点变成 2×2 像素块，平均 alpha 不变，深色玻璃上看不出区别。
 */
// ─────────────────────────────────────────────────────────────────────────────
// 烘焙与分层降级共用的视觉常量：只写一份，两条路径不会各调各的。
// ─────────────────────────────────────────────────────────────────────────────

/**
 * 壁纸等效 ContentScale.Crop 之后的放大倍数。分层降级路径与整屏烘焙共用，
 * 两处各写一个 1.16f 迟早会漂移。
 */
internal const val WallpaperZoom = 1.16f

/** 放大后整体上移的高度比例（视觉重心略高于屏幕中心）。同样两条路径共用。 */
internal const val WallpaperRise = 0.07f

/** 背景颗粒层的不透明度：整屏合成图与分层路径共用，避免两套浓度。 */
internal const val BackdropGrainAlpha = 0.22f

/** 卡片颗粒层的不透明度：卡皮烘焙与「小卡逐层画」共用同一个语义值。 */
internal const val CardGrainAlpha = 0.52f

/** 四角压暗：整屏合成图与半分辨率兜底贴图共用同一组 ARGB，避免两套颜色。 */
private val BackdropCornerArgb = intArrayOf(0x5C070912, 0x00000000, 0x00000000, 0x4D070912)

/**
 * 96px 颗粒噪点。整屏合成、卡皮烘焙、Compose 全分辨率画刷三方共用这一张：
 * 分别生成会得到不同随机序列，同屏两种颗粒质感，一眼假。
 * 只在首次访问时建一次（Random(71) 固定种子，跨版本稳定）。
 */
internal val GrainBitmap: Bitmap by lazy {
    val size = 96
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val random = Random(71)
    val pixels = IntArray(size * size)
    for (index in pixels.indices) {
        val roll = random.nextInt(100)
        val alpha = when {
            roll < 3 -> 40
            roll < 12 -> 22
            roll < 30 -> 9
            else -> 0
        }
        val rgb = if (random.nextBoolean()) 0xFFFFFF else 0x000000
        pixels[index] = (alpha shl 24) or rgb
    }
    bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
    bitmap
}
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

        // 6. 颗粒：原来是每帧一次整卡大小的全分辨率填充（2.5Mpx/帧），现在烘进卡皮。
        //    BitmapShader 平铺坐标就是位图像素坐标，噪点以 1 个半分辨率像素为一块，
        //    放大后是 2×2 物理像素的细颗粒；平均 alpha 与 0.52 语义完全一致。
        paint.alpha = (CardGrainAlpha * 255f).roundToInt()
        paint.shader = BitmapShader(GrainBitmap, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
        canvas.drawRect(0f, 0f, w, h, paint)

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
     * 整屏背景合成图：壁纸 + 夜色压暗 + 淡夜色 + 四角压暗 + 颗粒，一张 1:1 位图。
     *
     * 每帧的背景填充从「照片 + 压暗 + 颗粒」三层全屏（约 8.7Mpx）降到只贴这一张，
     * 而且不再需要 GPU 做 Crop / 1.16 缩放 / 平移，也不再采样照片纹理。
     * 只在「壁纸路径 / 容器像素尺寸」变化时调用**一次**，必须放在 IO 线程。
     *
     * 刻意不进 [cache]：整屏 ARGB_8888 约 10MB，和卡皮同量级，塞进 16MB 的
     * LruCache 会互相淘汰，把最常命中的卡皮挤出去。调用方自己持一个强引用。
     *
     * @param photo 已解码的壁纸位图（不复制、不持有，返回后即可释放）
     * @param size 容器真实像素尺寸（fillMaxSize 之后的大小）
     */
    fun backdrop(photo: Bitmap, size: IntSize): ImageBitmap {
        val w = max(1, size.width)
        val h = max(1, size.height)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // 照片要做缩放采样，必须开 FILTER_BITMAP_FLAG（双线性），与 Compose 的
        // FilterQuality.Low 等价；关掉会出现明显锯齿。
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val wf = w.toFloat()
        val hf = h.toFloat()

        // 1. 照片：等效 ContentScale.Crop，再绕中心放大 1.16 倍、整体上移 0.07h。
        //    先按 max(w/bw, h/bh)*1.16 缩放，再平移让图片中心落在 (w/2, h/2 - 0.07h)。
        val bw = photo.width.toFloat()
        val bh = photo.height.toFloat()
        val scale = max(wf / bw, hf / bh) * WallpaperZoom
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(
                wf * 0.5f - bw * scale * 0.5f,
                hf * (0.5f - WallpaperRise) - bh * scale * 0.5f,
            )
        }
        canvas.drawBitmap(photo, matrix, paint)

        // 2. 夜色 / 淡夜色 / 四角：与降级贴图共用同一段绘制，颜色只有一份。
        drawNightOverlay(canvas, wf, hf, paint)

        // 3. 颗粒：与 GrainBrush 同一张噪点、同一 alpha；BitmapShader 的平铺原点就是
        //    位图像素 (0,0)，和原来整屏 Spacer 在 (0,0) 铺 96px 噪点的相位一致。
        paint.alpha = (BackdropGrainAlpha * 255f).roundToInt()
        paint.shader = BitmapShader(GrainBitmap, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
        canvas.drawRect(0f, 0f, wf, hf, paint)

        return bitmap.asImageBitmap()
    }

    /**
     * 壁纸上的夜色压暗：5 段竖向 scrim + 一层极淡的夜色 + 四角压暗，按目标坐标系绘制。
     * 半分辨率兜底贴图与整屏合成图共用，避免两套颜色。
     */
    private fun drawNightOverlay(canvas: Canvas, w: Float, h: Float, paint: Paint) {
        paint.alpha = 255
        val positions = BackdropScrimStops.map { it.first }.toFloatArray()
        val colors = BackdropScrimStops.map { it.second.toArgb() }.toIntArray()
        paint.shader = LinearGradient(0f, 0f, 0f, h, colors, positions, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)

        paint.shader = null
        paint.color = BackdropTint.toArgb()
        canvas.drawRect(0f, 0f, w, h, paint)

        // 四角压暗一起烘进来：它也是整屏一层横向渐变，合并后不再单独画。
        paint.shader = LinearGradient(0f, 0f, w, 0f, BackdropCornerArgb, null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    /**
     * 分层降级路径用的半分辨率压暗贴图（无界尺寸 / 合成图不可用时的兜底）。
     */
    fun backdropScrim(size: IntSize): ImageBitmap {
        val key = "scrim:${size.width}x${size.height}"
        cache.get(key)?.let { return it }

        val bitmap = newBitmap(size)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        drawNightOverlay(canvas, bitmap.width.toFloat(), bitmap.height.toFloat(), paint)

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
