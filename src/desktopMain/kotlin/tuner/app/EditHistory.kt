// ============================================
// 【EditHistory.kt】撤回 / 重做（Undo / Redo）的历史栈
//
// 【用户要求（2026-10-04）】"做好撤回重做逻辑，要让用户能够用 Z 撤回（mac 是 command，win 是 ctrl，懂我意思）"
//
// 【为什么用"快照"而不是"反向操作"】
//   打轴里的编辑操作很多（建/删字帧、改边界、填简谱、升降八度、改调性、建/删关键帧、
//   自动捕捉/自动填谱……）。给每个操作写一个"反操作"要写十几份、而且极易漏掉某个副作用
//   （比如改调性会连带把所有简谱移调）。**快照**是"整块拍下来"：撤回 = 把那一块原样放回去，
//   永远不会出现"撤回一半"的怪状态。
//   · 快照里存的是**不可变 data class 的列表拷贝**（CharFrame / PitchKeyframe 都是 data class），
//     所以是浅拷贝、很便宜；一个几百字的工程也就几万个字节。
//   · 上限 100 步（够用且不会无限吃内存）；超出丢最老的。
//
// 【和旧的"撤回上一次删除"的关系】原来只有一次性快照（删掉的那个字帧/关键帧），
// 而且"之后又改过工程就撤不了"（revisionAfterDelete 检查）。现在升级成真正的历史栈：
// 旧 API（undoLastDelete / canUndoDelete）保留为**同一套历史**的入口，
// 行为从"只撤删除"变成"撤最近一步编辑"—— 这是用户要的语义（Z 撤回）。
// ============================================
package tuner.app

import tuner.model.CharFrame
import tuner.model.PitchKeyframe

/** 一次可撤回的编辑快照：只存"编辑会动到"的东西 */
data class ProjectSnapshot(
    val label: String,                    // 这一步干了什么（撤回时提示给用户看）
    val chars: List<CharFrame>,           // 所有字帧（含时间与简谱）
    val keyframes: List<PitchKeyframe>,   // 所有变调关键帧
    val selectedChar: Int?,               // 选中项也一起还原（撤回后光标还在原处，符合直觉）
    val selectedKeyframe: Int?,
    val key: Int,                         // 全曲调性
)

/**
 * 【历史栈】record 记一步；undo/redo 在两条栈之间搬。
 * 纯数据结构（不碰界面/引擎），所以可以单独测（UndoRedoTest）。
 */
class EditHistory(private val limit: Int = 100) {

    private val undoStack = ArrayDeque<ProjectSnapshot>()
    private val redoStack = ArrayDeque<ProjectSnapshot>()

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoDepth: Int get() = undoStack.size
    val redoDepth: Int get() = redoStack.size

    /** 记录一次"即将发生的编辑"之前的快照（所以要在改动**之前**调） */
    fun record(before: ProjectSnapshot) {
        undoStack.addLast(before)
        while (undoStack.size > limit) undoStack.removeFirst()   // 超上限丢最老的
        redoStack.clear()                                       // ★ 新编辑一旦发生，重做链就断了（标准行为）
    }

    /** 撤回：返回"要恢复到的快照"，并把当前状态推进重做栈 */
    fun undo(current: ProjectSnapshot): ProjectSnapshot? {
        val target = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(current)
        return target
    }

    /** 重做：返回"要恢复到的快照"，并把当前状态推回撤销栈 */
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
