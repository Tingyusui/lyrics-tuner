// ============================================
// 【Timeline.kt】视窗换算：时间轴的"取景框"
// 管三件事：① 帧↔像素换算 ② 滚轮缩放（锚在鼠标处） ③ 平移与夹取
// 只有数学，没有任何 UI 组件 —— 所以单测不用开窗口
// （视窗字段用了 compose 的快照状态 mutableStateOf：必须可观察，界面才会跟着重绘；
//   详见下面那两个字段上的注释 —— 这是"暂停时滚轮没反应"那个 bug 的修复）
// ============================================
package tuner.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.max
import kotlin.math.min

// ============================================
// 【Timeline 类】一个可变的"视窗状态"：
//   startFrame     = 视窗左边缘对应全曲的第几帧
//   framesPerPixel = 1 个像素代表多少帧（越小 = 放大越大）
// 所有轨道（波形/钢琴卷帘/变调轨）共用这一个实例 → 播放线跨轨对齐
// ============================================
class Timeline(
    startFrame: Long = 0L,
    framesPerPixel: Double = 40.0,       // 默认 40 帧/像素（40kHz 下约 1ms/像素）
    val totalFrames: Long = 0L,          // 全曲总帧数（夹取边界用）
    val minFramesPerPixel: Double = 1.0, // 缩放下限：每像素最少代表多少帧（再放大就没意义）
) {
    // ============================================
    // 【为什么这两个字段必须是 Compose 状态】
    // 它们以前是普通 var —— 滚轮平移时改了值，界面【不会重绘】，因为 Compose 根本不知道
    // 有东西变了。表现就是用户报的"没播放的时候滚轮没反应"：
    //   · 播放中：state.position 每 16ms 变一次 → 绘制块被重跑 → 顺手读到新 startFrame
    //             → 看起来滚轮"生效了"（其实是搭了播放线的便车）
    //   · 暂停中：没有任何东西触发重绘 → 滚轮、Ctrl+滚轮全部像死了一样
    // 改成 mutableStateOf 后，任何读写它的绘制/组合都会被正确失效重算。
    // 这也让"播放时才正常"这种假象消失 —— 两种状态行为一致。
    //
    // 注：model 层因此依赖 compose-runtime（快照状态），但仍然不依赖任何 UI 组件，
    //     纯数学测试照样能在没有窗口的情况下跑。
    //
    // 【private set】外部只能读，改动必须走下面的方法（保证夹取不被绕过）
    // ============================================
    var startFrame: Long by mutableStateOf(startFrame)   // 视窗左边缘对应全曲的第几帧
        private set
    var framesPerPixel: Double by mutableStateOf(framesPerPixel)   // 1 个像素代表多少帧（越小 = 放得越大）
        private set

    // 【视窗跨帧数】像素数 × 每像素帧数 = 这条轨道当前显示多少帧
    fun spanFrames(widthPx: Float): Long = (widthPx * framesPerPixel).toLong().coerceAtLeast(1)   // 视窗一共显示多少帧 = 像素数 × 每像素帧数

    // 【视窗右边缘】左边缘 + 跨度（夹在 [0, totalFrames] 内）
    fun endFrame(widthPx: Float): Long = min(totalFrames, startFrame + spanFrames(widthPx))   // 视窗右边缘的帧号（不超全曲总帧数）

    // ============================================
    // 【帧 → 像素 x】画波形/字帧/播放线都靠它
    // 公式：(帧 - 视窗左边缘) / 每像素帧数
    // ============================================
    fun xOf(frame: Long, widthPx: Float): Float =   // 帧 → 像素 x（画波形/字帧/播放线都靠它）
        ((frame - startFrame) / framesPerPixel).toFloat()

    // ============================================
    // 【像素 x → 帧】鼠标点击落在第几帧（点击定位、建字帧都靠它）
    // 公式：视窗左边缘 + x × 每像素帧数，再夹回 [0, totalFrames]
    // ============================================
    fun frameAt(x: Float, widthPx: Float): Long {   // 像素 x → 帧（鼠标点击定位靠它）
        val frame = startFrame + (x * framesPerPixel).toLong()   // 左边缘 + x × 每像素帧数
        return frame.coerceIn(0L, totalFrames)   // 夹回 [0, 总帧数]：点再远也不越界
    }

    // ============================================
    // 【平移】滚轮/拖动视口时调用；dxPixels 正 = 内容左移（看后面）
    // 夹取：视窗不许滑出 [0, totalFrames] 之外
    // ============================================
    fun panBy(dxPixels: Float, widthPx: Float) {   // 滚轮/拖动平移视口；dxPixels 正 = 内容左移（往后看）
        val span = spanFrames(widthPx)   // 当前跨度（夹取要用）
        val newStart = startFrame + (dxPixels * framesPerPixel).toLong()   // 新左边缘 = 原左边缘 + 平移量折算的帧数
        startFrame = newStart.coerceIn(0L, max(0L, totalFrames - span))   // 夹住：左不越 0、右不越曲尾
    }

    // 直接设视窗左边缘（整幅预览拖视口矩形用），同样夹取
    fun setStart(frame: Long, widthPx: Float) {   // 直接设左边缘（整幅预览拖视口矩形用）
        val span = spanFrames(widthPx)   // 当前跨度
        startFrame = frame.coerceIn(0L, max(0L, totalFrames - span))   // 同样夹取
    }

    // ============================================
    // 【缩放】factor > 1 = 放大（看清细节），< 1 = 缩小（看全曲）
    // 锚点 anchorX：鼠标所在的像素 —— 缩放前后鼠标指着同一帧（手稿"Ctrl+滚轮缩放视窗"）
    // 做法：① 先记下锚点帧 → ② 改每像素帧数（夹上下限） → ③ 反推新左边缘让锚点帧回到原 x
    // ============================================
    fun zoomAt(anchorX: Float, factor: Double, widthPx: Float) {   // 缩放：factor>1 放大、<1 缩小；锚点 = 鼠标位置（缩放前后指着同一帧）
        val anchorFrame = frameAt(anchorX, widthPx)            // ① 鼠标指着哪一帧
        // ② 改比例：除以 factor（>1 放大）；下限 minFramesPerPixel，
        //    上限 = 整曲塞进一屏（totalFrames / 像素数），防止"缩到比整曲还小"
        val maxFpp = (totalFrames / widthPx.coerceAtLeast(1f).toDouble()).coerceAtLeast(minFramesPerPixel)   // 缩放下限：整曲塞进一屏（再缩就没意义）
        framesPerPixel = (framesPerPixel / factor).coerceIn(minFramesPerPixel, maxFpp)   // 除以 factor；夹在 [最小, 整曲一屏] 之间
        // ③ 新左边缘 = 锚点帧 - 锚点像素 × 新比例（让锚点帧还停在鼠标下面）
        startFrame = (anchorFrame - (anchorX * framesPerPixel).toLong())   // 反推新左边缘，让锚点帧仍停在鼠标 x 下
            .coerceIn(0L, max(0L, totalFrames - spanFrames(widthPx)))
    }

    // 【视野内是否有某帧】画字帧/音符块前先问一句，省掉看不见的绘制
    fun isVisible(frame: Long, widthPx: Float): Boolean =   // 视野内是否有某帧（画之前先问一句，省掉看不见的绘制）
        frame >= startFrame && frame <= endFrame(widthPx)   // 两端都算可见
}
