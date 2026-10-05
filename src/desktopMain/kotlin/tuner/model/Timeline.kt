// 视窗换算：帧↔像素、滚轮缩放（锚在鼠标处）、平移与夹取。只有数学，单测不用开窗口。
package tuner.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.max
import kotlin.math.min

// 一个可变的视窗状态。所有轨道（波形/钢琴卷帘/变调轨）共用同一个实例 → 播放线跨轨对齐。
class Timeline(
    startFrame: Long = 0L,
    framesPerPixel: Double = 40.0,       // 默认 40 帧/像素（40kHz 下约 1ms/像素）
    val totalFrames: Long = 0L,          // 全曲总帧数（夹取边界用）
    val minFramesPerPixel: Double = 1.0, // 缩放下限：每像素最少代表多少帧（再放大就没意义）
) {
    // 必须是 Compose 状态：以前用普通 var 时滚轮平移改了值界面不重绘，表现为"暂停时滚轮没反应"
    // （播放中看着正常，只是因为 position 每 16ms 变一次、搭了播放线的便车）。private set = 改动必须走下面的方法，夹取不被绕过。
    // 注：model 层因此依赖 compose-runtime，但仍不依赖任何 UI 组件，纯数学测试照样能跑。
    var startFrame: Long by mutableStateOf(startFrame)   // 视窗左边缘对应全曲的第几帧
        private set
    var framesPerPixel: Double by mutableStateOf(framesPerPixel)   // 1 个像素代表多少帧（越小 = 放得越大）
        private set

    fun spanFrames(widthPx: Float): Long = (widthPx * framesPerPixel).toLong().coerceAtLeast(1)   // 视窗一共显示多少帧 = 像素数 × 每像素帧数

    fun endFrame(widthPx: Float): Long = min(totalFrames, startFrame + spanFrames(widthPx))   // 视窗右边缘的帧号（不超全曲总帧数）

    fun xOf(frame: Long, widthPx: Float): Float =   // 帧 → 像素 x（画波形/字帧/播放线都靠它）
        ((frame - startFrame) / framesPerPixel).toFloat()

    fun frameAt(x: Float, widthPx: Float): Long {   // 像素 x → 帧（鼠标点击定位靠它）
        val frame = startFrame + (x * framesPerPixel).toLong()   // 左边缘 + x × 每像素帧数
        return frame.coerceIn(0L, totalFrames)   // 夹回 [0, 总帧数]：点再远也不越界
    }

    fun panBy(dxPixels: Float, widthPx: Float) {   // 滚轮/拖动平移视口；dxPixels 正 = 内容左移（往后看）
        val span = spanFrames(widthPx)   // 当前跨度（夹取要用）
        val newStart = startFrame + (dxPixels * framesPerPixel).toLong()   // 新左边缘 = 原左边缘 + 平移量折算的帧数
        startFrame = newStart.coerceIn(0L, max(0L, totalFrames - span))   // 夹住：左不越 0、右不越曲尾
    }

    fun setStart(frame: Long, widthPx: Float) {   // 直接设左边缘（整幅预览拖视口矩形用）
        val span = spanFrames(widthPx)   // 当前跨度
        startFrame = frame.coerceIn(0L, max(0L, totalFrames - span))   // 同样夹取
    }

    // factor > 1 = 放大。缩放前后鼠标必须指着同一帧：先记锚点帧 → 改每像素帧数 → 反推新左边缘。
    fun zoomAt(anchorX: Float, factor: Double, widthPx: Float) {   // 缩放：factor>1 放大、<1 缩小；锚点 = 鼠标位置（缩放前后指着同一帧）
        val anchorFrame = frameAt(anchorX, widthPx)            // ① 鼠标指着哪一帧
        val maxFpp = (totalFrames / widthPx.coerceAtLeast(1f).toDouble()).coerceAtLeast(minFramesPerPixel)   // 缩放下限：整曲塞进一屏（再缩就没意义）
        framesPerPixel = (framesPerPixel / factor).coerceIn(minFramesPerPixel, maxFpp)   // 除以 factor；夹在 [最小, 整曲一屏] 之间
        startFrame = (anchorFrame - (anchorX * framesPerPixel).toLong())   // 反推新左边缘，让锚点帧仍停在鼠标 x 下
            .coerceIn(0L, max(0L, totalFrames - spanFrames(widthPx)))
    }

    fun isVisible(frame: Long, widthPx: Float): Boolean =   // 视野内是否有某帧（画之前先问一句，省掉看不见的绘制）
        frame >= startFrame && frame <= endFrame(widthPx)   // 两端都算可见
}
