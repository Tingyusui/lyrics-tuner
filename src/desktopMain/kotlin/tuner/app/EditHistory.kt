// 撤回/重做：整块快照而不是"反操作" —— 编辑操作太多，漏写一个副作用就会出现"撤回一半"的怪状态。
// 快照是不可变字段列表的拷贝（浅拷贝，几百字的工程几万字节），上限 100 步、超了丢最老的。
// undoLastDelete / canUndoDelete 是同一套历史的旧入口，语义已变成"撤最近一步编辑"。
package tuner.app

import tuner.model.CharFrame
import tuner.model.PitchKeyframe

data class ProjectSnapshot(
    val label: String,
    val chars: List<CharFrame>,
    val keyframes: List<PitchKeyframe>,
    val selectedChar: Int?,
    val selectedKeyframe: Int?,
    val key: Int,
)

class EditHistory(private val limit: Int = 100) {

    private val undoStack = ArrayDeque<ProjectSnapshot>()
    private val redoStack = ArrayDeque<ProjectSnapshot>()

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoDepth: Int get() = undoStack.size
    val redoDepth: Int get() = redoStack.size

    /** 必须在改动之前调：存的是编辑前的快照 */
    fun record(before: ProjectSnapshot) {
        undoStack.addLast(before)
        while (undoStack.size > limit) undoStack.removeFirst()
        redoStack.clear()                                       // ★ 新编辑一旦发生，重做链就断了（标准行为）
    }

    fun undo(current: ProjectSnapshot): ProjectSnapshot? {
        val target = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(current)
        return target
    }

    fun redo(current: ProjectSnapshot): ProjectSnapshot? {
        val target = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(current)
        return target
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }
}
