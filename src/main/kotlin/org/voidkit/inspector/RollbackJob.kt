package org.voidkit.inspector

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.Container
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.RotatedPillarBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import java.util.concurrent.CompletableFuture

/** Forward and inverse operations share the same conditional write path. */
class RollbackJob private constructor(
    val rows: List<InspectorDb.QueryRow>, private val dim: String,
    private val rate: Int, private val total: Int, val undoId: Long? = null
) {
    val previewNormal = rows.count { it.action == Actions.BREAK }
    val previewRemove = rows.count { it.action == Actions.PLACE }
    val previewItems = rows.count { it.action == Actions.CONTAINER_TAKE }
    val previewSkipped = total - rows.size
    private val invalid = HashSet<BlockPos>()
    private var prepare: CompletableFuture<Pair<Long,List<InspectorDb.QueryRow>>>? = null
    private var commit: CompletableFuture<Void>? = null
    private var cursor = 0
    var changed = 0
        private set

    fun invalidate(world: String, pos: BlockPos) {
        if (world == dim) invalid.add(pos.immutable())
    }

    fun step(server: MinecraftServer, db: InspectorDb, journal: RollbackJournal, actor: String, label: String): String? {
        val undo = undoId != null
        val verb = if (undo) "撤销" else "回滚"
        if (rows.isEmpty()) return "$verb 完成，安全跳过 $total 条，未修改世界"
        val level = server.allLevels.firstOrNull { it.dimension().location().toString() == dim }
            ?: return "$verb 中止，维度 $dim 不可用"
        if (prepare == null) {
            if (db.stats()["pending"] != 0L) return "审计队列正在写入，请稍后重新预览"
            prepare = journal.reserve(db,rows,actor,dim,label,undoId)
            return null
        }
        if (!prepare!!.isDone || commit?.isDone == false) return null
        commit?.join()
        val (id, accepted) = prepare!!.join()
        if (cursor >= accepted.size) return "$verb #$id 完成，实际修改 $changed 处，保护或冲突跳过 ${total-changed} 条"
        val result = linkedMapOf<Long,Boolean>()
        repeat(minOf(rate,accepted.size-cursor)) {
            val row = accepted[cursor++]
            val pos = BlockPos(row.x,row.y,row.z)
            val ok = pos !in invalid && level.hasChunkAt(pos) && !level.isOutsideBuildHeight(pos) &&
                level.worldBorder.isWithinBounds(pos) && change(level,pos,row,undo)
            result[row.id] = ok
            if (ok) changed++
        }
        commit = journal.finishSteps(id,undo,result)
        return null
    }

    private fun change(level: ServerLevel, pos: BlockPos, row: InspectorDb.QueryRow, undo: Boolean): Boolean {
        val live = level.getBlockState(pos)
        if (row.action == Actions.CONTAINER_TAKE) return editSlot(level,pos,row,undo)
        val state = simple(row) ?: return false
        if (live.hasBlockEntity() || level.getBlockEntity(pos) != null) return false
        val remove = (row.action == Actions.PLACE) != undo
        if (remove && live != state || !remove && live != Blocks.AIR.defaultBlockState()) return false
        // Do not trigger attached blocks, redstone, inventories, fluids or falling blocks.
        for (dir in Direction.values()) {
            val near = pos.relative(dir)
            if (!level.hasChunkAt(near)) return false
            val n = level.getBlockState(near)
            if (!n.isAir && !plain(n)) return false
        }
        if (!remove && (!state.canSurvive(level,pos) || level.getEntities(null,AABB(pos)).isNotEmpty())) return false
        val target = if (remove) Blocks.AIR.defaultBlockState() else state
        if (!level.setBlock(pos,target,Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE or Block.UPDATE_SUPPRESS_DROPS)) {
            check(level.getBlockState(pos) == live) { "方块写入结果不确定" }
            return false
        }
        check(level.getBlockState(pos) == target) { "方块写入后状态不一致" }
        return true
    }

    private fun editSlot(level: ServerLevel, pos: BlockPos, r: InspectorDb.QueryRow, undo: Boolean): Boolean {
        val state = level.getBlockState(pos)
        if (!isStorage(state) || storageKey(state) != r.state) return false
        val box = level.getBlockEntity(pos) as? Container ?: return false
        if (level.players().any { player -> player.containerMenu.slots.any { it.container === box } }) return false
        if (r.slot !in 0 until box.containerSize || r.amount < 1 || r.remaining < 0) return false
        if (!StackEvidence.allowed(r.material,r.nbt,approved())) return false
        val tag = Nbt.decode(r.nbt) ?: return false
        val original = ItemStack.parse(level.registryAccess(),tag).orElse(null) ?: return false
        fun saved(item: ItemStack) = Nbt.itemNbt(item,level.registryAccess())
        // 避免解析器静默丢弃未知字段后用默认物品替换。反向撤销使用相同的约束。
        if (Nbt.decode(saved(original)) != Nbt.decode(r.nbt)) return false
        val max = minOf(original.maxStackSize,box.maxStackSize)
        if (original.isEmpty || Nbt.itemId(original) != r.material || original.count > max ||
            original.count - r.remaining != r.amount || !box.canPlaceItem(r.slot,original)) return false
        val expected = if (undo) original.count else r.remaining
        val current = box.getItem(r.slot)
        if (expected == 0) {
            if (!current.isEmpty) return false
        } else if (current.count != expected || !StackEvidence.sameKind(saved(current),r.nbt) || !ItemStack.isSameItemSameComponents(current,original)) return false
        val count = if (undo) r.remaining else original.count
        val wanted = if (count == 0) ItemStack.EMPTY else original.copy().also { it.count = count }
        val toWrite = wanted.copy()
        if (count > 0 && !StackEvidence.sameKind(saved(toWrite),r.nbt)) return false
        box.setItem(r.slot,toWrite)
        box.setChanged()
        check(ItemStack.matches(wanted,box.getItem(r.slot)) &&
            (count == 0 || StackEvidence.sameKind(saved(box.getItem(r.slot)),r.nbt))) { "容器写入结果不确定" }
        return true
    }

    companion object {
        // Deliberately exclude ticking blocks, machines, multipart structures and block entities.
        private fun approved() = InspectorStore.config.let { it.idSet(it.restorePlainModItems) }
        private fun plain(s: BlockState) = !s.hasBlockEntity() && s.fluidState.isEmpty &&
            Nbt.blockId(s).startsWith("minecraft:") && !s.isSignalSource &&
            (s.block.javaClass == Block::class.java || s.block.javaClass == RotatedPillarBlock::class.java)

        fun storageKey(s: BlockState): String =
            if (s.block == Blocks.BARREL) s.setValue(net.minecraft.world.level.block.BarrelBlock.OPEN,false).toString()
            else s.toString()

        fun isStorage(s: BlockState) = s.block == Blocks.BARREL ||
            (s.block == Blocks.CHEST && s.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) ==
                net.minecraft.world.level.block.state.properties.ChestType.SINGLE)

        private fun simple(row: InspectorDb.QueryRow): BlockState? {
            if (row.nbt != null || row.action !in setOf(Actions.BREAK,Actions.PLACE)) return null
            val id = ResourceLocation.tryParse(row.material) ?: return null
            val block = BuiltInRegistries.BLOCK.getOptional(id).orElse(null) ?: return null
            val state = if (row.state == null) {
                // v1 never recorded the replaced block. Never remove a block on this evidence.
                if (row.action != Actions.BREAK) return null
                block.stateDefinition.possibleStates.singleOrNull()
            } else block.stateDefinition.possibleStates.firstOrNull { it.toString() == row.state }
            return state?.takeIf { plain(it) && !it.isAir }
        }

        fun create(rows: List<InspectorDb.QueryRow>, includeMachines: Boolean, machineNamespaces: Set<String>,
                   blocksPerSecond: Int, dim: String, restoreItems: Boolean = false, undoId: Long? = null): RollbackJob {
            require(!includeMachines) { "机器结构缺少完整状态，禁止自动改写" }
            val tasks = rows.filter { row ->
                row.world == dim && row.latest && row.material.substringBefore(':') !in machineNamespaces &&
                    when (row.action) {
                        Actions.CONTAINER_TAKE -> restoreItems && row.state != null && row.slot >= 0 &&
                            row.remaining >= 0 && row.amount > 0 && row.nbt != null &&
                            StackEvidence.allowed(row.material,row.nbt,approved())
                        else -> simple(row) != null
                    }
            }.distinctBy { Triple(it.x,it.y,it.z) }
            return RollbackJob(tasks,dim,blocksPerSecond.coerceIn(1,512),rows.size,undoId)
        }
    }
}
