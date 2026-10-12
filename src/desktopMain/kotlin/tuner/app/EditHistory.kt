// 撤回/重做：整块快照而不是"反操作" —— 编辑操作太多，漏写一个副作用就会出现"撤回一半"的怪状态。
// 快照是不可变字段列表的拷贝（浅拷贝，几百字的工程几万字节），上限 100 步、超了丢最老的。
package tuner.app

import tuner.model.CharFrame
import tuner.model.PitchKeyframe

// lyricsText 也要进快照：文本与字帧按下标对应，撤了字帧却不还原文本，撤销"自动填谱/导入"后字与槽就对不上了。
data class ProjectSnapshot(
    val label: String,
    val chars: List<CharFrame>,
    val keyframes: List<PitchKeyframe>,
    val selectedChar: Int?,
    val selectedKeyframe: Int?,
    val key: Int,
    val lyricsText: String,
)

class EditHistory(private val limit: Int = 100) {

    private val undoStack = ArrayDeque<ProjectSnapshot>()
    private val redoStack = ArrayDeque<ProjectSnapshot>()
    private var lastWasRecord = false

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoDepth: Int get() = undoStack.size
    val redoDepth: Int get() = redoStack.size

    /**
     * 必须在改动之前调：存的是编辑前的快照。
     * coalesce=true 且上一步也是同类记录（中间没撤销/重做过）时不再压新快照：逐字敲歌词会一次压一步，
     * 攒到上限就把真正的编辑挤出历史；合并后"这一段连续敲字"整体一步就能撤回。
     */
    fun record(before: ProjectSnapshot, coalesce: Boolean = false) {
        if (coalesce && lastWasRecord && undoStack.lastOrNull()?.label == before.label) {
            redoStack.clear()                                       // 新编辑一旦发生，重做链就断了（标准行为）
            return
        }
        undoStack.addLast(before)
        while (undoStack.size > limit) undoStack.removeFirst()
        redoStack.clear()                                           // ★ 新编辑一旦发生，重做链就断了（标准行为）
        lastWasRecord = true
    }

    fun undo(current: ProjectSnapshot): ProjectSnapshot? {
        val target = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(current)
        lastWasRecord = false
        return target
    }

    fun redo(current: ProjectSnapshot): ProjectSnapshot? {
        val target = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(current)
        lastWasRecord = false
        return target
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastWasRecord = false
    }
}
