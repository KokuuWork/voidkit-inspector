package org.voidkit.inspector

import net.minecraft.core.BlockPos

/** Historical v1 records can be decoded for review, never applied without matching after-images. */
class UndoJob private constructor(
    private val dim: String,
    private val includeMachines: Boolean,
    private val blocksPerSecond: Int,
    /** 撤销任务，已按原 job 应用顺序的倒序排列。 */
    internal val tasks: List<Task>,
) {

    /** 单个撤销动作，由 journal 里的 [UndoAction] 反向映射而来。 */
    internal sealed interface Task

    /** 把该位置恢复成回滚前的方块（material 为 air 表示当时是空气）。坐标用标量存，应用期才构造 BlockPos。 */
    internal class UndoBlockTask(val x: Int, val y: Int, val z: Int, val material: String, val nbt: ByteArray?) : Task {
        internal val pos: BlockPos get() = BlockPos(x, y, z)
    }

    /** 把回滚塞进容器的物品再取出来。 */
    internal class UndoTakeItemsTask(val x: Int, val y: Int, val z: Int, val material: String, val amount: Int) : Task {
        internal val pos: BlockPos get() = BlockPos(x, y, z)
    }

    // ---------------- 统计（主线程写） ----------------

    companion object {

        private const val AIR = "minecraft:air"

        /**
         * 由 journal 记录构造撤销任务。纯数据操作（倒序 + 标量坐标），
         * 可在查询线程调用；BlockPos 与注册名解析推迟到主线程应用期。
         */
        fun create(entry: JournalEntry, blocksPerSecond: Int): UndoJob {
            // 撤销 = 原应用顺序的倒序
            val tasks = entry.actions.reversed().map { a ->
                when (a) {
                    is UndoBlockState -> UndoBlockTask(a.x, a.y, a.z, a.material, a.nbt)
                    is UndoItemsInserted -> UndoTakeItemsTask(a.x, a.y, a.z, a.material, a.amount)
                }
            }
            return UndoJob(entry.dim, entry.includeMachines, blocksPerSecond, tasks)
        }
    }
}
