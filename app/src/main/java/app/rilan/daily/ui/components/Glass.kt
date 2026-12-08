package app.rilan.daily.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.rilan.daily.core.AiText
import app.rilan.daily.core.WallpaperInfo
import app.rilan.daily.ui.theme.RilanColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// ─────────────────────────────────────────────────────────────────────────────
// 背景：深靛蓝的夜、月光与地平线的杏桃。壁纸退到远处，只负责给玻璃提供折射。
// ─────────────────────────────────────────────────────────────────────────────

@Composable
fun AppBackdrop(
    wallpaper: WallpaperInfo?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var photo by remember { mutableStateOf<ImageBitmap?>(null) }
    // 整屏合成图 = 壁纸（Crop + 1.16 放大 + 上移）+ 夜色 + 四角 + 颗粒，一张 1:1 位图。
    // 单一强引用：整屏 ARGB_8888 约 10MB，塞进 BakedGlass 的 16MB LruCache 会把
    // 最常命中的卡皮挤掉（两者面积相当，正好互相淘汰），所以这里各管各的。
    // 旧图只被 Crossfade 的过渡持有，600ms 结束后自然释放，不留第二份副本。
    var composed by remember { mutableStateOf<ImageBitmap?>(null) }

    // 按屏幕短边解码，并限制解码总像素：横屏 4K 壁纸全量解码极易 OOM，
    // 旧版按长边解码在 Crossfade 期间两张位图叠加接近 46MB，低内存机型会闪退、
    // 滚动时大位图合成也会卡顿。短边尺寸已够铺满竖屏（上面还压着两层 scrim）。
    val metrics = LocalContext.current.resources.displayMetrics
    // Crop 到竖屏时，决定清晰度的是屏幕长边（照片的短边会被拉满整屏），
    // 按短边解码会让 4K 壁纸只剩 960px，放大 5 倍后整屏发糊。
    val targetEdge = maxOf(metrics.widthPixels, metrics.heightPixels)

    LaunchedEffect(wallpaper?.path, targetEdge) {
        val path = wallpaper?.path
        if (path == null) {
            photo = null
            // 无壁纸时立刻丢掉旧合成图，否则清壁纸会残影，也白白占着 10MB。
            composed = null
            return@LaunchedEffect
        }
        photo = withContext(Dispatchers.IO) {
            runCatching { photoBitmap(path, targetEdge) }.getOrNull()
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        // 容器真实像素尺寸（fillMaxSize 之后的实际大小）。不用 displayMetrics 蒙：
        // 分屏、折叠屏、手势条下两者并不相等，尺寸错了合成图会被拉伸/裁切。
        val dst = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
            IntSize(constraints.maxWidth, constraints.maxHeight)
        } else {
            IntSize.Zero
        }

        // 烘焙只依赖「壁纸路径 + 容器像素尺寸」。photo 是同一路径的解码产物，
        // 放进 key 只为解码完成后自动接上烘焙；滚动中的每帧重组、滚动位置变化
        // 都不会改这些 key，因此不存在「滑动时重新烘焙」的路径。
        LaunchedEffect(wallpaper?.path, dst, photo) {
            val path = wallpaper?.path
            val source = photo
            if (path == null || source == null || dst == IntSize.Zero) return@LaunchedEffect
            val baked = withContext(Dispatchers.IO) {
                runCatching { BakedGlass.backdrop(source.asAndroidBitmap(), dst) }.getOrNull()
            }
            // 失败时置空 → 回落到下面的分层路径（4 层），比黑屏/错图安全；
            // 正在烘新壁纸时旧值仍在这里，画面保持上一张，绝不留白。
            composed = baked
        }

        // 每天一张必应壁纸，铺满整屏；卡片是它上面的一张半透明玻璃。
        Crossfade(
            targetState = composed,
            // 旧合成图 → 新合成图，与原壁纸切换同一节奏：600ms 仍然够柔和，
            // 两张整屏位图同时合成的窗口也最短。
            animationSpec = tween(600),
            label = "bakedBackdrop",
        ) { baked ->
            if (baked != null) {
                // 背景每帧只剩这一层 1:1 纹理填充。
                Spacer(
                    Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawImage(
                                image = baked,
                                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                                // 合成图按容器像素 1:1 绘制，任何高质量采样都是白费。
                                filterQuality = FilterQuality.Low,
                            )
                        }
                )
            } else {
                // 烘焙中 / 烘焙失败 / 无界尺寸：保留改造前的分层路径。
                Crossfade(
                    targetState = photo,
                    animationSpec = tween(600),
                    label = "dailyWallpaper",
                ) { bmp ->
                    if (bmp != null) LayeredWallpaperBackdrop(bmp) else NoWallpaperBackdrop()
                }
            }
        }

        content()
    }
}

/**
 * 分层降级路径：壁纸 + 半分辨率压暗贴图 + 颗粒。
 * 只在合成图就绪前（首帧、烘焙中、烘焙失败、尺寸无界）出现，不是常态。
 */
@Composable
private fun LayeredWallpaperBackdrop(photo: ImageBitmap) {
    Box(Modifier.fillMaxSize()) {
        Image(
            bitmap = photo,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    // 与 BakedGlass.backdrop 里的矩阵共用同一组常量，两条路径不能各写一套。
                    scaleX = WallpaperZoom
                    scaleY = WallpaperZoom
                    translationY = size.height * -WallpaperRise
                },
        )
        // 一层深靛蓝的夜色压住照片的亮部，保证白字与玻璃上方的可读性。
        Spacer(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val dst = IntSize(
                        size.width.roundToInt(),
                        size.height.roundToInt(),
                    )
                    val scrim = runCatching { BakedGlass.backdropScrim(dst) }.getOrNull()
                    onDrawBehind {
                        if (scrim != null) {
                            drawImage(
                                image = scrim,
                                dstSize = dst,
                                // 纯渐变 + 噪点的半分辨率贴图，2px 阶梯看不出来，
                                // 用 None 把 GPU 采样成本减半。
                                filterQuality = FilterQuality.None,
                            )
                        } else {
                            drawRect(BackdropScrim)
                            drawRect(BackdropTint)
                        }
                    }
                }
        )
        Spacer(
            Modifier
                .fillMaxSize()
                .drawBehind { drawRect(GrainBrush, alpha = BackdropGrainAlpha) }
        )
    }
}

private val BackdropScrim = Brush.verticalGradient(*BackdropScrimStops.toTypedArray())

/** 四角压暗：烘焙进壁纸压暗贴图，降级路径也用它。 */
private val BackdropCorners = Brush.horizontalGradient(
    listOf(Color(0x5C070912), Color.Transparent, Color.Transparent, Color(0x4D070912))
)

@Composable
private fun FallbackBackdrop() {
    Spacer(
        Modifier
            .fillMaxSize()
            .graphicsLayer()
            .drawWithCache {
                val center = Offset(size.width * 0.18f, size.height * 0.08f)
                val radius = size.width * 0.9f
                val glow = Brush.radialGradient(
                    listOf(RilanColors.Moon.copy(alpha = 0.08f), Color.Transparent),
                    center = center,
                    radius = radius,
                )
                onDrawBehind {
                    drawRect(RilanColors.Ink)
                    drawCircle(glow, radius = radius, center = center)
                    // 没有壁纸时也保留四角压暗，和照片状态看起来一致。
                    drawRect(BackdropCorners)
                    drawRect(GrainBrush, alpha = 0.26f)
                }
            }
    )
}

/**
 * 完全没有壁纸（首次启动、解码失败）：夜幕 + 月光 + 四角压暗。
 * 改造前整屏那层 0.22 颗粒同样叠在没有壁纸的状态上，这里补回同一层，观感不变。
 */
@Composable
private fun NoWallpaperBackdrop() {
    Box(Modifier.fillMaxSize()) {
        FallbackBackdrop()
        Spacer(
            Modifier
                .fillMaxSize()
                .drawBehind { drawRect(GrainBrush, alpha = BackdropGrainAlpha) }
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 玻璃：折射 + 厚度 + 细边 + 颗粒 + 一道会随滑动移动的反光
// ─────────────────────────────────────────────────────────────────────────────

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(30.dp),
    strong: Boolean = false,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    sheen: Float = 0.34f,
    content: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.992f else 1f,
        animationSpec = spring(stiffness = 520f, dampingRatio = 0.78f),
        label = "glassPress",
    )

    // 卡皮预烘：不在 draw 阶段同步跑 BakedGlass.card。大卡首次进入组合时
    // 像素尺寸要等布局完成才知道，这里用 onSizeChanged 拿到尺寸后丢到后台线程烘，
    // 烘好之前先用逐层渐变兜底——避免第一帧在渲染回调里做软件 Canvas 卡一下。
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    var skin by remember { mutableStateOf<ImageBitmap?>(null) }
    val bakeMinHeightPx = with(LocalDensity.current) { 320.dp.toPx() }
    LaunchedEffect(cardSize, strong, sheen) {
        val target = cardSize
        skin = if (target.width > 0 && target.height > 0 && target.height >= bakeMinHeightPx) {
            withContext(Dispatchers.Default) {
                runCatching { BakedGlass.card(target, strong, sheen) }.getOrNull()
            }
        } else {
            null
        }
    }

    Box(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            // 不用 Modifier.shadow：黑色投影叠在深色玻璃上就是用户看到的
            // 「半透明黑矩形」，每张卡都有、非常显眼。玻璃的厚度和轮廓
            // 由下面 drawWithCache 里的顶/侧双层细边 + 顶部高光表达，足够立体。
            .clip(shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onClick,
                    )
                } else Modifier
            ),
    ) {
        // 玻璃本体：大卡的静态渐变 + 颗粒走半分辨率烘焙贴图（每帧一次纹理填充），
        // 小卡保持逐层绘制。顶部高光 / 双层描边仍在全分辨率下画，避免发糊。
        Spacer(
            Modifier
                .matchParentSize()
                .onSizeChanged { cardSize = it }
                // 独立 RenderNode：卡片装饰（半分辨率卡皮 + 颗粒 + 高光）不随内容滚动
                // 每帧重录，滚动时只重录列表本身。默认 Auto 且 alpha=1，不进离屏缓冲。
                .graphicsLayer()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val topFill = if (strong) {
                        RilanColors.SurfaceRaised.copy(alpha = 0.54f)
                    } else {
                        RilanColors.SurfaceRaised.copy(alpha = 0.46f)
                    }
                    val deepMid = RilanColors.Deep.copy(alpha = if (strong) 0.58f else 0.65f)
                    val bottomFill = if (strong) {
                        RilanColors.Ink.copy(alpha = 0.70f)
                    } else {
                        RilanColors.Ink.copy(alpha = 0.76f)
                    }
                    val fill = Brush.verticalGradient(
                        0f to topFill,
                        0.42f to deepMid,
                        1f to bottomFill,
                    )
                    val coldLight = Brush.radialGradient(
                        listOf(RilanColors.Moon.copy(alpha = 0.11f), Color.Transparent),
                        center = Offset(w * 0.08f, 0f),
                        radius = w * 0.86f,
                    )
                    val warmLight = Brush.radialGradient(
                        listOf(RilanColors.Dawn.copy(alpha = 0.07f), Color.Transparent),
                        center = Offset(w * 0.98f, h),
                        radius = w * 0.7f,
                    )
                    val sheenX = w * (sheen.coerceIn(0f, 1f) * 1.15f - 0.1f)
                    val sheenBrush = Brush.linearGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.055f),
                            Color.White.copy(alpha = 0.016f),
                            Color.Transparent,
                        ),
                        start = Offset(sheenX, 0f),
                        end = Offset(sheenX + w * 0.46f, h),
                    )
                    val innerShadow = Brush.verticalGradient(
                        0.93f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.06f),
                    )
                    val lineY = 1.2.dp.toPx()
                    val topLine = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.34f),
                            Color.White.copy(alpha = 0.12f),
                            Color.Transparent,
                        ),
                        startX = w * 0.08f,
                        endX = w * 0.92f,
                    )
                    val dst = IntSize(w.roundToInt(), h.roundToInt())
                    // 卡皮由 LaunchedEffect 在后台预烘；这里只查结果，不触发烘焙。
                    val baked = skin
                    onDrawBehind {
                        if (baked != null) {
                            drawImage(
                                image = baked,
                                dstSize = dst,
                                // 半分辨率贴图，但翻页/入场有 0.958–1.0 的非整数缩放，
                                // 最近邻会出摩尔纹与 2px 阶梯，保留双线性。
                                filterQuality = FilterQuality.Low,
                            )
                        } else {
                            drawRect(fill)
                            drawCircle(coldLight, radius = w * 0.86f, center = Offset(w * 0.08f, 0f))
                            drawCircle(warmLight, radius = w * 0.7f, center = Offset(w * 0.98f, h))
                            drawRect(sheenBrush)
                            drawRect(innerShadow)
                            // 小卡 / 烘焙失败：颗粒仍在全分辨率逐层画，行为与改造前一致。
                            drawRect(GrainBrush, alpha = CardGrainAlpha)
                        }
                        drawLine(
                            brush = topLine,
                            start = Offset(w * 0.08f, lineY),
                            end = Offset(w * 0.92f, lineY),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                }
        )

        // 双层边：外层环境光 + 内层倒角。放在同一个 layer 里——
        // 之前两条边分属不同 RenderNode，缩放/翻页时 AA 与取整不同步，会看到双边错位。
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer()
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.30f),
                            Color.White.copy(alpha = 0.055f),
                            RilanColors.Dawn.copy(alpha = 0.13f),
                            Color.White.copy(alpha = 0.14f),
                        ),
                    ),
                    shape = shape,
                )
                .padding(1.4.dp)
                .border(
                    width = 0.6.dp,
                    color = Color.White.copy(alpha = 0.075f),
                    shape = shape,
                )
        )
        Box(Modifier.padding(contentPadding), content = content)
    }
}


// ─────────────────────────────────────────────────────────────────────────────
// 小部件
// ─────────────────────────────────────────────────────────────────────────────

@Composable
fun GlassPill(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = RilanColors.TextSecondary,
    background: Color = Color(0x16FFFFFF),
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .clip(CircleShape)
            .background(background)
            .border(0.75.dp, Color.White.copy(alpha = 0.13f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        leading?.invoke()
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = RilanColors.Text,
    size: Dp = 44.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = 560f, dampingRatio = 0.72f),
        label = "iconPress",
    )
    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .shadow(8.dp, CircleShape, clip = false, spotColor = Color(0xFF1C2A4A))
            .clip(CircleShape)
            .background(
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.13f),
                        Color.White.copy(alpha = 0.045f),
                    )
                )
            )
            .border(
                0.75.dp,
                Brush.linearGradient(
                    listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.07f))
                ),
                CircleShape,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(size * 0.43f),
        )
    }
}

@Composable
fun SectionLabel(
    text: String,
    accent: Color = RilanColors.Moon,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.95f))
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = accent.copy(alpha = 0.92f),
            letterSpacing = 0.5.sp,
        )
        Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** 分割线的横向渐变与宽度无关，全应用共用一个画刷，列表里不再逐条 new。 */
private val DividerBrush = Brush.horizontalGradient(
    listOf(
        Color.Transparent,
        Color.White.copy(alpha = 0.16f),
        Color.White.copy(alpha = 0.10f),
        Color.Transparent,
    )
)

@Composable
fun GlassDivider(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            // 1dp（常见密度正好 2px）：0.75dp 在滚动时会落在不同小数像素上，
            // 抗锯齿覆盖每帧变化，低 alpha 细线会「呼吸」——这是「手感怪」的视觉来源之一。
            .height(1.dp)
            .background(DividerBrush)
    )
}

@Composable
fun EmptyState(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 38.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .border(0.8.dp, RilanColors.TextTertiary.copy(alpha = 0.5f), CircleShape)
            )
            Box(
                Modifier
                    .size(3.dp)
                    .clip(CircleShape)
                    .background(RilanColors.Moon.copy(alpha = 0.75f))
            )
        }
        Text(title, style = MaterialTheme.typography.titleSmall, color = RilanColors.TextSecondary)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = RilanColors.TextTertiary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
fun ErrorLine(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        color = RilanColors.Danger.copy(alpha = 0.92f),
        style = MaterialTheme.typography.bodySmall,
    )
}

// ─────────────────────────────────────────────────────────────────────────────
// AI 文本展示（内容由外部 MCP 写入）
// ─────────────────────────────────────────────────────────────────────────────

/** 一行 AI 文本：level 0=正文，1/2/3=标题级别，-1=列表项。 */
private class AiLine(val text: AnnotatedString, val level: Int)

private fun parseAiLines(text: String): List<AiLine> {
    val out = ArrayList<AiLine>(24)
    text.lineSequence().forEach { raw ->
        val line = raw.trim()
        if (line.isEmpty()) return@forEach
        when {
            line.startsWith("###") -> out += AiLine(inlineMarkdown(line.removePrefix("###").trim()), 3)
            line.startsWith("##") -> out += AiLine(inlineMarkdown(line.removePrefix("##").trim()), 2)
            line.startsWith("#") -> out += AiLine(inlineMarkdown(line.removePrefix("#").trim()), 1)
            line.startsWith("- ") || line.startsWith("• ") -> out += AiLine(inlineMarkdown(line.drop(2)), -1)
            else -> out += AiLine(inlineMarkdown(line), 0)
        }
    }
    return out
}

@Composable
fun AiMarkdown(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = RilanColors.TextSecondary,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
) {
    // 解析结果按原文缓存。HomeState 每 60 秒会被心跳/天气推进一次，
    // 不缓存的话几十行正文每次都要重跑正则、重建 AnnotatedString，
    // 文本参数变化还会让每行重新排版，正好砸在滑动的某一帧上。
    val lines = remember(text) { parseAiLines(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEach { line ->
            when (line.level) {
                3 -> Text(
                    line.text,
                    style = style.copy(fontWeight = FontWeight.SemiBold, fontSize = style.fontSize * 1.04f),
                    color = RilanColors.Text,
                )
                2 -> Text(
                    line.text,
                    style = style.copy(fontWeight = FontWeight.SemiBold, fontSize = style.fontSize * 1.08f),
                    color = RilanColors.Text,
                )
                1 -> Text(
                    line.text,
                    style = style.copy(fontWeight = FontWeight.SemiBold, fontSize = style.fontSize * 1.12f),
                    color = RilanColors.Text,
                )
                -1 -> Row {
                    Text("·", color = RilanColors.Moon, style = style, modifier = Modifier.padding(end = 8.dp))
                    Text(line.text, style = style, color = color)
                }
                else -> Text(line.text, style = style, color = color)
            }
        }
    }
}

/** 粗体标记只编译一次：AI 总结可能几十行，逐行 new Regex 会在滚动/心跳重组时白白吃主线程。 */
private val BOLD_MARKDOWN = Regex("\\*\\*(.+?)\\*\\*")

private fun inlineMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    var index = 0
    BOLD_MARKDOWN.findAll(text).forEach { match ->
        append(text.substring(index, match.range.first))
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = RilanColors.Text)) {
            append(match.groupValues[1])
        }
        index = match.range.last + 1
    }
    if (index < text.length) append(text.substring(index))
}

@Composable
fun AiBlock(
    ai: AiText,
    emptyHint: String,
    modifier: Modifier = Modifier,
    onGenerate: (() -> Unit)? = null,
    buttonLabel: String = "AI 解读",
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(9.dp)) {
        SectionLabel("AI 解读", RilanColors.Dawn)
        when {
            ai.loading -> LoadingLines()
            ai.hasContent -> AiMarkdown(ai.content)
            ai.error != null -> {
                ErrorLine(ai.error)
                if (onGenerate != null) TextAction(buttonLabel, onGenerate)
            }
            else -> {
                Text(
                    emptyHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = RilanColors.TextTertiary,
                )
                if (onGenerate != null) TextAction(buttonLabel, onGenerate)
            }
        }
    }
}

@Composable
fun TextAction(
    text: String,
    onClick: () -> Unit,
    color: Color = RilanColors.Moon,
    modifier: Modifier = Modifier,
) {
    Text(
        text,
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        style = MaterialTheme.typography.labelLarge,
        color = color,
    )
}

@Composable
fun LoadingLines(modifier: Modifier = Modifier, lines: Int = 3) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    // 只拿到 State，在 graphicsLayer 里读 value：每帧只改图层 alpha，
    // 不触发重组、也不触发重绘，刷新时滑动不会被几行省略号拖慢。
    val shimmer = transition.animateFloat(
        initialValue = 0.16f,
        targetValue = 0.38f,
        animationSpec = infiniteRepeatable(tween(1200), RepeatMode.Reverse),
        label = "shimmerAlpha",
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(lines) { index ->
            Box(
                Modifier
                    .fillMaxWidth(if (index == lines - 1) 0.62f else 1f - index * 0.07f)
                    .height(10.dp)
                    .graphicsLayer { alpha = shimmer.value * 0.5f }
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}

@Composable
fun LoadingDots(color: Color = RilanColors.Moon) {
    val transition = rememberInfiniteTransition(label = "dots")
    val p = transition.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "dotP",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { i ->
            Box(
                Modifier
                    .size(4.dp)
                    .graphicsLayer {
                        val phase = (p.value * 2 * Math.PI + i).toFloat()
                        alpha = 0.22f + 0.78f * ((kotlin.math.sin(phase) + 1f) / 2f)
                    }
                    .clip(CircleShape)
                    .background(color)
            )
        }
    }
}

@Composable
fun ScreenTitle(
    eyebrow: String,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .width(20.dp)
                        .height(1.dp)
                        .background(RilanColors.Moon.copy(alpha = 0.65f))
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    eyebrow,
                    style = MaterialTheme.typography.labelMedium,
                    color = RilanColors.Moon.copy(alpha = 0.82f),
                    letterSpacing = 0.8.sp,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.headlineLarge.copy(
                    shadow = Shadow(Color(0x66000000), Offset(0f, 2f), 14f)
                ),
                color = RilanColors.Text,
            )
            if (subtitle != null) {
                Spacer(Modifier.height(5.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = RilanColors.TextTertiary,
                )
            }
        }
        actions?.invoke()
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 材质工具
// ─────────────────────────────────────────────────────────────────────────────

/** 背景照片：只在 IO 线程解码一次，并缩到屏幕长边附近，避免大图 OOM。 */
private fun photoBitmap(path: String, targetEdge: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    if (longest <= 0) return null
    // 背景还有 1.16 倍放大，留一点余量；inSampleSize 只能是 2 的幂。
    val limit = if (targetEdge > 0) targetEdge * 1.16f else 2200f
    var sample = 1
    while (longest / sample > limit) sample *= 2
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val source = BitmapFactory.decodeFile(path, options) ?: return null
    return source.asImageBitmap()
}

private val Grain: ImageBitmap by lazy {
    // 噪点像素由 BakedGlass 生成：全分辨率画刷和烘焙必须用同一张，否则两条路径的颗粒质感分叉。
    // asImageBitmap() 只是包装同一个 Bitmap，不复制像素。
    GrainBitmap.asImageBitmap()
}

/** 全分辨率颗粒画刷：小卡 / 分层背景 / 无壁纸这三种降级路径仍用它。 */
private val GrainBrush: ShaderBrush by lazy {
    ShaderBrush(ImageShader(Grain, TileMode.Mirror, TileMode.Mirror))
}
