package org.voidkit.inspector

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.Container
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.BlockHitResult
import org.voidkit.core.VoidkitCore
import org.voidkit.core.api.ApiJson
import org.voidkit.core.api.ApiRouter
import org.voidkit.core.api.Feature
import org.voidkit.core.api.VoidkitServer
import org.voidkit.core.api.VoidkitServices
import org.voidkit.core.util.ConfigFiles
import org.voidkit.core.util.Msg
import org.voidkit.core.util.Text
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 操作审计模块。
 *
 * ## 记录什么（「该记的记」）
 *
 * | 事件 | 触发 | 默认 |
 * |---|---|---|
 * | 玩家破坏 / 放置方块 | [BlockEvent.BreakEvent] / [BlockEvent.EntityPlaceEvent] | 记（含方块实体 NBT） |
 * | 玩家容器拿取 / 放入 | [PlayerContainerEvent] 开合快照 diff | 记（含物品 NBT） |
 * | 玩家击杀实体 | [LivingDeathEvent] | 记 |
 * | 苦力怕 / TNT 爆炸 | [ExplosionEvent.Detonate] | 记（`#creeper` `#tnt`） |
 * | 末影人搬方块 | [BlockEvent.EntityPlaceEvent]（非玩家实体） | 记（`#enderman`） |
 * | 玩家丢 / 捡物品 | [ItemTossEvent] / [ItemEntityPickupEvent] | 默认不记（太吵） |
 *
 * ## 不记什么（「不该记的不记」）
 *
 * 靠 [Source] 分类把「机械臂 / 管道 / 假玩家」识别为自动化来源、默认丢弃；树叶腐烂、
 * 流体流动等自然来源也默认丢弃。这是对付机械动力 / Mek / AE2 产线的核心：
 * 一条产线一分钟几万次方块变化，全记进去既拖慢写入，又稀释真正的违规行为记录。
 * 详情见 [InspectorConfig] 的「来源闸门」。
 *
 * ## 查询（「查得快」）
 *
 * - 检查模式：`/inspect` 后左键/右键方块，异步查该方块历史，不卡主线程。
 * - 参数查询：`/inspect lookup u:玩家 r:半径 t:1h a:place`，keyset 分页翻页。
 * - 所有查询走独立线程池 + WAL 多读，游戏主线程只做 O(1) 入队，不影响 TPS。
 */
class InspectorFeature : Feature() {

    companion object {
        /** 查询类权限：模式开关 / here / lookup / page / chain / status —— 给版主。 */
        const val NODE_VIEW = "voidkit.inspector"
        const val NODE_CONTENTS = "voidkit.inspector.contents"

        /** 回滚（preview / rollback）—— 会**改世界**，单独一个节点。 */
        const val NODE_ROLLBACK = "voidkit.inspector.rollback"

        /** 清理历史（purge）—— 会**删数据**，单独一个节点。 */
        const val NODE_PURGE = "voidkit.inspector.purge"
    }


    override val id = "inspector"
    override val displayName = "操作审计"
    override val description = "方块/容器/实体操作审计：检查模式 + 查询，SQLite 存储"

    /** 数据库句柄。onServerStart 打开，onServerStop 关闭。 */
    private var db: InspectorDb? = null

    /** 回滚撤销日志。onServerStart 打开，onServerStop 关闭（与审计库共文件，WAL 一写多读）。 */
    private var journal: RollbackJournal? = null

    /** 处于检查模式的玩家。 */
    private val inspecting = ConcurrentHashMap.newKeySet<UUID>()

    /** 玩家打开容器时的快照，关闭时 diff 出拿取/放入。 */
    private val openContainers = ConcurrentHashMap<UUID, OpenContainer>()

    /** 玩家最近一次查询，供 `/inspect page` 翻页。 */
    private val lookups = ConcurrentHashMap<UUID, LookupState>()

    /** 玩家最近一次回滚预览（preview 与 rollback 用同一批数据，防止预览一套执行另一套）。 */
    private val pendingRollback = ConcurrentHashMap<UUID, PendingRollback>()

    /** 进行中的回滚/撤销任务（同一时刻最多一个）。 */
    private var rollbackRun: RollbackRun? = null

    /** 一次回滚预览：预览指纹（用于 rollback 校验）+ 构造好的回滚任务 + 创建时间 + 整链审计信息。 */
    private class PendingRollback(val key: String, val job: RollbackJob, val createdAt: Long, val chainAudit: ChainAudit? = null)

    /**
     * 一次正在执行的回滚/撤销：任务（[RollbackJob] 或 [UndoJob]，都实现 [SteppedJob]）
     * + 发起人（报告与审计的 actor，发起时记下名字防止下线后取不到）+ 启动时间 + 目标维度
     * + journal 标签。回滚任务带 includeMachines 与整链审计信息；撤销任务带 undoEntryId。
     */
    private class RollbackRun(
        val job: RollbackJob,
        val playerUuid: UUID,
        val executorName: String,
        val startedAt: Long,
        val dim: String,
        val label: String = "",
        val includeMachines: Boolean = false,
        val chainAudit: ChainAudit? = null,
        val undoEntryId: Long = -1L,
        val undoCentroid: Triple<Int, Int, Int>? = null,
        val undoActionCount: Int = 0,
    )

    /** 整链回滚完成后写进审计库的标记：位置取链中心，tag 形如 `chain:<玩家>:<链id>`。 */
    private class ChainAudit(val world: String, val x: Int, val y: Int, val z: Int, val tag: String, val eventCount: Int, val executor: String)

    // ---------- 速率限制（主线程单线程访问，无需加锁） ----------

    private var tickWindow = 0L
    private var tickCount = 0
    private var secWindow = 0L
    private val secCount = HashMap<String, Int>()

    private var purgeTick = 0

    // ---------- 生命周期 ----------

    override fun onServerStart(server: MinecraftServer) {
        InspectorStore.load()
        if (db == null) {
            val path = ConfigFiles.resolve(InspectorStore.config.databaseFile)
            val c = InspectorStore.config
            db = InspectorDb(
                path,
                c.queueCapacity,
                c.batchSize,
                c.flushIntervalMs,
                c.queryThreads,
                c.purgeBatchSize,
            ).also { it.open() }
            // 撤销日志与审计库共一个 SQLite 文件（WAL 一写多读）
            if (journal == null) {
                journal = RollbackJournal(path).also { it.open() }
            }
        }
        purgeTick = 0
    }

    override fun onServerStop(server: MinecraftServer) {
        journal?.close()
        journal = null
        db?.close()
        db = null
        inspecting.clear()
        openContainers.clear()
        lookups.clear()
        pendingRollback.clear()
        rollbackRun = null
    }

    override fun onReload(server: MinecraftServer) {
        InspectorStore.load()
        pendingRollback.clear()
        openContainers.clear()
    }

    override fun onSecond(server: MinecraftServer) {
        // 已提交意图但未完成的操作由日志锁定。
        pendingRollback.entries.removeIf { now() - it.value.createdAt > InspectorStore.config.rollbackPreviewTtlSeconds * 1000L }
        tickRollback(server)
        if (!enabled) return
        // 每 6 小时清理一次过期记录
        if (++purgeTick >= 6 * 3600) {
            purgeTick = 0
            schedulePurge()
        }
    }

    /** 回滚/撤销任务每秒推进一批，跑完把报告发给发起人。随后按任务类型落 journal 与审计。 */
    private fun tickRollback(server: MinecraftServer) {
        val run = rollbackRun ?: return
        val player = server.playerList.getPlayer(run.playerUuid)
        val report = try {
            if (db?.completeHistory() != true) {
                "审计写入有缺口，已停止自动回滚，请核对记录"
            } else if (!enabled || !InspectorStore.config.rollbackEnabled || player == null ||
                !VoidkitServices.permission().has(player.createCommandSourceStack(), NODE_ROLLBACK)) {
                "权限或在线状态变化，停止后续写入，请核查已执行记录"
            } else run.job.step(server, db ?: return, journal ?: return, run.executorName, run.label) ?: return
        } catch (e: Exception) {
            VoidkitCore.LOG.error("回滚中止，禁止自动重放", e)
            "回滚中止，请离线核对 vk_steps 与世界备份"
        }
        rollbackRun = null
        VoidkitCore.LOG.info("[审计回滚] {}", report)
        if (player != null) Msg.info(player, report)
        if (run.job.changed == 0) return
        if (run.undoEntryId >= 0) {
            val c = run.undoCentroid ?: Triple(0, 0, 0)
            enqueue(
                LogEvent(now(), run.dim, c.first, c.second, c.third, run.executorName, null,
                    SourceKind.UNDO, Actions.ROLLBACK, "undo:${run.undoEntryId}", run.job.changed, null)
            )
        }
        // 整链回滚的审计：回滚本身也是一次世界改动，得能查到「谁在何时回滚了哪条链」。
        // 沿用现有 Source 入库机制，来源标记为 CHAIN；actor 记发起回滚的管理员。
        val audit = run.chainAudit
        if (audit != null) {
            enqueue(
                LogEvent(now(), audit.world, audit.x, audit.y, audit.z, audit.executor, null,
                    SourceKind.CHAIN, Actions.ROLLBACK, audit.tag, run.job.changed, null)
            )
        }
    }

    private fun schedulePurge() {
        val cfg = InspectorStore.config
        if (cfg.retentionDays <= 0) return
        db?.schedulePurge(System.currentTimeMillis() - cfg.retentionDays * 86_400_000L)
    }

    // ---------- 速率闸门 ----------

    /** 单 tick 预算 + 单来源每秒预算，都过了才放行。 */
    private fun admit(actor: String): Boolean {
        val cfg = InspectorStore.config
        val now = System.currentTimeMillis()

        // 50ms ≈ 1 tick
        val tw = now / 50
        if (tw != tickWindow) {
            tickWindow = tw
            tickCount = 0
        }
        if (tickCount >= cfg.maxEventsPerTick) { db?.markGap(); return false }
        tickCount++

        val sw = now / 1000
        if (sw != secWindow) {
            secWindow = sw
            secCount.clear()
        }
        val n = (secCount[actor] ?: 0) + 1
        secCount[actor] = n
        if (n > cfg.maxPerSourcePerSecond) { db?.markGap(); return false }
        return true
    }

    private fun enqueue(e: LogEvent) {
        if (e.action in setOf(Actions.BREAK, Actions.PLACE, Actions.PLACE_FIRE, Actions.CONTAINER_TAKE, Actions.CONTAINER_PUT, Actions.STATE_BEFORE, Actions.STATE_AFTER)) {
            val pos = BlockPos(e.x,e.y,e.z)
            rollbackRun?.job?.invalidate(e.world,pos)
            for (pending in pendingRollback.values) pending.job.invalidate(e.world,pos)
        }
        db?.offer(e)
    }

    private fun dimBlacklisted(level: Level): Boolean =
        level.dimension().location().toString() in InspectorStore.worldBlacklist

    private fun dim(level: Level): String = level.dimension().location().toString()

    private fun now(): Long = System.currentTimeMillis()

    // ---------- 方块事件 ----------

    /**
     * 玩家/自动化破坏方块。**加载器无关** —— 平台层（`platform/<loader>/InspectorEvents.kt`）
     * 只负责把事件解包成这几个纯 MC 参数，判定与落库全在这里。
     */
    fun onBlockBreak(level: ServerLevel, pos: BlockPos, state: BlockState, player: Player?) {
        if (!enabled || !InspectorStore.config.logBlockBreak) return
        if (dimBlacklisted(level)) return

        val kind = Source.kindOfPlayer(player)
        val actor: String
        val uuid: String?
        when (kind) {
            SourceKind.PLAYER -> {
                if (!InspectorStore.config.logPlayer) return
                actor = Source.playerName(player!!)
                uuid = Source.playerUuid(player!!)
            }
            SourceKind.AUTOMATION -> {
                if (!InspectorStore.config.logAutomation) return
                actor = Source.automationName(level, pos)
                uuid = null
            }
            else -> return
        }

        val material = Nbt.blockId(state)
        if (material in InspectorStore.blockBlacklist) return
        if (!admit(actor)) return

        // 破坏发生在方块实体被移除之前，此时还能读到它的内容（箱子里有什么）
        enqueue(
            LogEvent(now(), dim(level), pos.x, pos.y, pos.z, actor, uuid, kind,
                Actions.BREAK, material, 1, Nbt.blockEntityNbt(level, pos), state.toString())
        )
    }

    /** 放置方块（玩家放置 / 末影人搬 / 自然生成）。加载器无关，参数由平台层解包。 */
    fun onBlockPlace(
        level: ServerLevel,
        pos: BlockPos,
        placedBlock: BlockState,
        replacedAir: Boolean,
        entity: Entity?,
    ) {
        if (!enabled || !InspectorStore.config.logBlockPlace) return
        if (dimBlacklisted(level)) return

        val kind = Source.kindOfEntity(entity)
        val actor: String
        val uuid: String?
        when (kind) {
            SourceKind.PLAYER -> {
                if (!InspectorStore.config.logPlayer) return
                val p = entity as net.minecraft.world.entity.player.Player
                actor = Source.playerName(p)
                uuid = Source.playerUuid(p)
            }
            SourceKind.AUTOMATION -> {
                if (!InspectorStore.config.logAutomation) return
                actor = Source.automationName(level, pos)
                uuid = null
            }
            SourceKind.NATURAL -> {
                val name = Source.naturalName(entity!!)
                if (!(InspectorStore.config.logNatural || name in InspectorStore.alwaysLog)) return
                actor = name
                uuid = null
            }
            else -> return
        }

        val material = Nbt.blockId(placedBlock)
        if (material in InspectorStore.blockBlacklist) return
        if (!admit(actor)) return

        // 玩家点火 / 放岩浆单独落一个动作码，方便 `/inspect lookup a:fire` 精准追责；
        // 火焰蔓延、岩浆流动属于自然来源，不走这条（见 onBlockPlace 的自然分支）。
        val action = if (kind == SourceKind.PLAYER &&
            (material == "minecraft:fire" || material == "minecraft:lava")
        ) Actions.PLACE_FIRE else Actions.PLACE

        enqueue(
            LogEvent(now(), dim(level), pos.x, pos.y, pos.z, actor, uuid, kind,
                action, material, 1, Nbt.blockEntityNbt(level, pos), placedBlock.toString().takeIf { replacedAir })
        )
    }

    // ---------- 爆炸（苦力怕 / TNT 的「该记」） ----------

    /** 爆炸（苦力怕 / TNT / 凋灵 / 恶魂）。加载器无关：来源名由平台层判好传进来。 */
    fun onExplosion(level: ServerLevel, affectedBlocks: List<BlockPos>, sourceName: String) {
        if (!enabled) return
        if (dimBlacklisted(level)) return

        val name = sourceName
        // 只记可识别的敌对爆炸来源（默认 #creeper #tnt #wither #ghast）
        if (!InspectorStore.config.logNatural && name !in InspectorStore.alwaysLog) return

        var logged = 0
        for (pos in affectedBlocks) {
            val state = level.getBlockState(pos)
            if (state.isAir) continue
            val material = Nbt.blockId(state)
            if (material in InspectorStore.blockBlacklist) continue
            if (!admit(name)) return
            enqueue(
                LogEvent(now(), dim(level), pos.x, pos.y, pos.z, name, null, SourceKind.NATURAL,
                    Actions.BREAK, material, 1, Nbt.blockEntityNbt(level, pos), state.toString())
            )
            if (++logged >= 500) { if (affectedBlocks.size > 500) db?.markGap(); break }
        }
    }

    // ---------- 容器拿取 / 放入 ----------

    // 当场冻结原生序列化数据。不能只保留 ItemStack.copy，模组能力可能会继续变化。
    private class Snapshot(val id: String, val count: Int, val data: ByteArray?) {
        fun same(other: Snapshot): Boolean = count == 0 && other.count == 0 ||
            (id == other.id && StackEvidence.sameKind(data, other.data))
    }
    private class OpenContainer(
        val world: String, val pos: BlockPos, val menu: AbstractContainerMenu,
        val owner: BlockEntity, val inventory: List<Snapshot>, val before: Map<Int, Snapshot>,
        val direct: Boolean, var shared: Boolean = false,
    )

    fun onContainerOpen(player: ServerPlayer, menu: AbstractContainerMenu) {
        openContainers.remove(player.uuid)
        if (!enabled || !InspectorStore.config.logContainers || !InspectorStore.config.logPlayer) return
        if (Source.kindOfPlayer(player) != SourceKind.PLAYER || dimBlacklisted(player.level())) return
        val open = capture(player, menu) ?: return
        openContainers.values.filter { it.world == open.world && it.pos == open.pos }.forEach {
            open.shared = true
            it.shared = true
        }
        openContainers[player.uuid] = open
        val actor = Source.playerName(player)
        val p = open.pos
        val id = Nbt.blockId(open.owner.blockState)
        if (id !in InspectorStore.blockBlacklist && admit(actor)) {
            enqueue(LogEvent(now(),open.world,p.x,p.y,p.z,actor,Source.playerUuid(player),
                SourceKind.PLAYER,Actions.OPEN,id,1,null))
        }
    }

    fun onContainerClose(player: ServerPlayer, menu: AbstractContainerMenu) {
        val open = openContainers[player.uuid] ?: return
        if (open.menu !== menu) return
        openContainers.remove(player.uuid)
        if (!enabled || !InspectorStore.config.logContainers || !InspectorStore.config.logPlayer) return
        if (dim(player.level()) != open.world || dimBlacklisted(player.level())) return
        val after = capture(player,menu) ?: return
        if (open.owner !== after.owner || open.before.keys != after.before.keys) return
        val state = open.owner.blockState
        val keys = open.before.keys.filter { key ->
            val a = open.before.getValue(key)
            val b = after.before.getValue(key)
            a.count != b.count || !a.same(b)
        }
        if (keys.size > 256) db?.markGap()
        for (key in keys.take(256)) {
            val a = open.before.getValue(key)
            val b = after.before.getValue(key)
            // 同一物品在机器中充电、消耗耐久等不代表玩家取走并放回了两件物品。
            if (a.id == b.id && a.count == b.count && !a.same(b)) {
                logDelta(player,open,a,a.count,Actions.STATE_BEFORE,null,key)
                logDelta(player,open,b,b.count,Actions.STATE_AFTER,null,key)
                continue
            }
            val same = a.same(b)
            val taken = a.count - if (same) b.count else 0
            val put = b.count - if (same) a.count else 0
            fun count(items: List<Snapshot>) = items.filter { it.same(a) }.sumOf { it.count.toLong() }
            val exact = taken > 0 && open.direct && after.direct && !open.shared && keys.size == 1 &&
                (b.count == 0 || same) && RollbackJob.isStorage(state) && a.data != null &&
                count(after.inventory) - count(open.inventory) == taken.toLong()
            if (taken > 0) logDelta(player,open,a,taken,Actions.CONTAINER_TAKE,
                if (exact) RollbackJob.storageKey(state) else null,key,b.count)
            if (put > 0) logDelta(player,open,b,put,Actions.CONTAINER_PUT,null,key)
        }
    }

    fun onLogout(player: ServerPlayer) {
        inspecting.remove(player.uuid)
        openContainers.remove(player.uuid)
        lookups.remove(player.uuid)
        pendingRollback.remove(player.uuid)
    }

    private fun capture(player: ServerPlayer, menu: AbstractContainerMenu): OpenContainer? {
        var owner: BlockEntity? = null
        val items = linkedMapOf<Int,Snapshot>()
        var direct = true
        var bytes = 0L
        fun freeze(stack: ItemStack): Snapshot {
            if (stack.isEmpty) return Snapshot("",0,null)
            val raw = Nbt.itemNbt(stack,player.level().registryAccess()) ?: error("物品无法持久化")
            bytes += raw.size
            check(bytes <= 4L * 1024 * 1024) { "单次容器快照超过 4 MiB" }
            return Snapshot(Nbt.itemId(stack),stack.count,raw)
        }
        try {
            if (AuditStorage.matches(menu)) {
                val storage = AuditStorage.fromMenu(menu) ?: return null
                owner = storage.owner
                if (owner.level !== player.level() || owner.isRemoved) return null
                direct = false // 包装器只供审计，不产生自动补物依据。
                for (index in 0 until storage.size) items[index] = freeze(storage.stack(index))
            } else for (slot in menu.slots) {
                val block = slot.container as? BlockEntity ?: org.voidkit.inspector.platform.neoforge.InspectorEvents.slotOwner(slot) ?: continue
                if (owner != null && owner !== block) return null
                if (block.level !== player.level() || block.isRemoved) return null
                owner = block
                if (slot.container !== block) direct = false
                val index = slot.getContainerSlot()
                if (index < 0 || items.containsKey(index) || items.size >= 512) {
                    db?.markGap()
                    return null
                }
                items[index] = freeze(slot.item)
            }
            val block = owner ?: return null
            val pos = block.blockPos.immutable()
            if (!player.level().hasChunkAt(pos) || player.level().getBlockEntity(pos) !== block) return null
            if (Nbt.blockId(block.blockState) in InspectorStore.blockBlacklist) return null
            val inv = player.inventory
            val inventory = if (direct && RollbackJob.isStorage(block.blockState))
                (0 until inv.containerSize).map { freeze(inv.getItem(it)) } + freeze(menu.carried)
                else emptyList()
            return OpenContainer(dim(player.level()),pos,menu,block,inventory,items,direct)
        } catch (ex: Exception) {
            db?.markGap()
            VoidkitCore.LOG.warn("审计容器快照失败，跳过本次记录并暂停自动回滚。原因 {}",ex.javaClass.simpleName)
            return null
        }
    }

    private fun logDelta(player: ServerPlayer, open: OpenContainer, stack: Snapshot, amount: Int, action: Int,
                         state: String?, slot: Int, remaining: Int = -1) {
        if (amount <= 0 || stack.id in InspectorStore.itemBlacklist) return
        val actor = Source.playerName(player)
        if (!admit(actor)) return
        val pos = open.pos
        enqueue(LogEvent(now(),open.world,pos.x,pos.y,pos.z,actor,Source.playerUuid(player),
            SourceKind.PLAYER,action,stack.id,amount,stack.data,state,slot,remaining))
    }

    // ---------- 击杀 ----------

    /** 击杀实体。加载器无关：受害者与击杀者由平台层从事件解包。 */
    fun onDeath(victim: Entity, killer: ServerPlayer) {
        if (!enabled || !InspectorStore.config.logPlayer || !InspectorStore.config.logKills) return
        val level = victim.level() as? ServerLevel ?: return
        if (dimBlacklisted(level)) return
        if (Source.kindOfPlayer(killer) != SourceKind.PLAYER) return

        val actor = Source.playerName(killer)
        if (!admit(actor)) return
        val victimId = BuiltInRegistries.ENTITY_TYPE.getKey(victim.type)?.toString() ?: "unknown"
        val p = victim.blockPosition()
        enqueue(
            LogEvent(now(), dim(level), p.x, p.y, p.z, actor, Source.playerUuid(killer),
                SourceKind.PLAYER, Actions.KILL, victimId, 1, null)
        )
    }

    // ---------- 丢 / 捡（默认关） ----------

    /** 玩家丢出物品（默认关）。加载器无关。 */
    fun onToss(player: Player, itemEntity: ItemEntity) {
        if (!enabled || !InspectorStore.config.logPlayer || !InspectorStore.config.logItemDropPickup) return
        if (Source.kindOfPlayer(player) != SourceKind.PLAYER) return
        val level = player.level() as? ServerLevel ?: return
        if (dimBlacklisted(level)) return
        val stack = itemEntity.item
        val material = Nbt.itemId(stack)
        if (material in InspectorStore.itemBlacklist) return
        val actor = Source.playerName(player)
        if (!admit(actor)) return
        val p = player.blockPosition()
        enqueue(
            LogEvent(now(), dim(level), p.x, p.y, p.z, actor, Source.playerUuid(player),
                SourceKind.PLAYER, Actions.DROP, material, stack.count, Nbt.itemNbt(stack, level.registryAccess()))
        )
    }

    /** 玩家捡起物品（默认关）。加载器无关。 */
    fun onPickup(player: Player, stack: ItemStack) {
        if (!enabled || !InspectorStore.config.logPlayer || !InspectorStore.config.logItemDropPickup) return
        if (Source.kindOfPlayer(player) != SourceKind.PLAYER) return
        val level = player.level() as? ServerLevel ?: return
        if (dimBlacklisted(level)) return
        if (stack.isEmpty) return
        val material = Nbt.itemId(stack)
        if (material in InspectorStore.itemBlacklist) return
        val actor = Source.playerName(player)
        if (!admit(actor)) return
        val p = player.blockPosition()
        enqueue(
            LogEvent(now(), dim(level), p.x, p.y, p.z, actor, Source.playerUuid(player),
                SourceKind.PLAYER, Actions.PICKUP, material, stack.count, Nbt.itemNbt(stack, level.registryAccess()))
        )
    }

    // ---------- 检查模式 ----------

    /**
     * 检查模式的方块点击。**加载器无关**。
     *
     * @return true = 该玩家的方块交互已被审计吃掉（平台层应 `setCanceled(true)`），
     *         false = 不在检查模式，平台层不要干预。
     */
    fun onInspectClick(player: ServerPlayer, pos: BlockPos): Boolean {
        if (!enabled || player.uuid !in inspecting || !VoidkitServices.permission().has(player.createCommandSourceStack(), NODE_VIEW)) return false
        // 一次点击可能同时触发两只手或多个破坏阶段。仍然拦截交互，只查询一次。
        val last = lookups[player.uuid]
        if (last?.clickTick == player.tickCount && last.spec.x == pos.x && last.spec.y == pos.y &&
            last.spec.z == pos.z && last.spec.world == dim(player.level())) return true
        inspectBlock(player, pos)
        return true
    }

    private fun inspectBlock(player: ServerPlayer, pos: BlockPos) {
        val spec = InspectorDb.QuerySpec(world = dim(player.level()), x = pos.x, y = pos.y, z = pos.z, limit = AuditMenu.PAGE_SIZE)
        runLookup(player, LookupState(spec, clickTick = player.tickCount))
    }

    private class LookupState(
        val spec: InspectorDb.QuerySpec, val gui: Boolean = true, val clickTick: Int? = null,
        val previous: List<Long?> = emptyList(), val stockPage: Int? = null,
    ) {
        var cursor: Long? = null
    }

    private fun allowed(player: ServerPlayer, st: LookupState): Boolean =
        enabled && lookups[player.uuid] === st && !player.isRemoved &&
            VoidkitServices.permission().has(player.createCommandSourceStack(), NODE_VIEW)

    private fun runLookup(player: ServerPlayer, st: LookupState) {
        val store = db ?: run { Msg.err(player, "数据库未就绪"); return }
        val server = VoidkitServer.get() ?: return
        lookups[player.uuid] = st
        if (!allowed(player, st)) return
        if (st.stockPage != null) {
            renderGui(player, st, InspectorDb.QueryResult(emptyList(), null))
            return
        }
        val menu = player.containerMenu
        store.queryAsync(st.spec).whenComplete { res, err ->
            server.execute {
                if (db !== store || !allowed(player, st)) return@execute
                if (err != null) {
                    Msg.err(player, "查询失败，请重试")
                    return@execute
                }
                st.cursor = res.nextCursor
                if (!st.gui) renderText(player, res, "查询结果")
                else if (player.containerMenu === menu) renderGui(player, st, res)
            }
        }
    }

    /** 只允许近距离单点查看。不会从历史数据反序列化物品，也不会触发未生成的战利品。 */
    private fun stockAt(player: ServerPlayer, st: LookupState): List<StockItem>? {
        val s = st.spec
        val level = player.level()
        if (st.clickTick == null || s.world != dim(level) || dimBlacklisted(level) ||
            !VoidkitServices.permission().has(player.createCommandSourceStack(), NODE_CONTENTS)) return null
        val pos = BlockPos(s.x ?: return null, s.y ?: return null, s.z ?: return null)
        if (!level.hasChunkAt(pos) || !player.blockPosition().closerThan(pos, 22.0)) return null
        val block = level.getBlockEntity(pos) ?: return null
        if (block.isRemoved || Nbt.blockId(block.blockState) in InspectorStore.blockBlacklist) return null
        return try {
            val view = AuditStorage.current(block) ?: return null
            (0 until view.size).mapNotNull { i ->
                val stack = view.stack(i)
                if (stack.isEmpty) return@mapNotNull null
                val id = Nbt.itemId(stack)
                if (id in InspectorStore.itemBlacklist) null else StockItem(i, id, stack.count)
            }
        } catch (ex: RuntimeException) {
            VoidkitCore.LOG.warn("无法读取容器库存：{}", ex.javaClass.simpleName)
            null
        }
    }

    private fun renderGui(player: ServerPlayer, st: LookupState, res: InspectorDb.QueryResult) {
        val s = st.spec
        val stock = stockAt(player, st)
        val tab = if (st.stockPage != null) AuditTab.STOCK else
            AuditTab.entries.firstOrNull { it.action == s.action } ?: AuditTab.ALL
        if (tab == AuditTab.STOCK && stock == null) {
            Msg.err(player, "无法查看库存，请靠近容器后重新检查")
            return
        }
        val title = if (tab == AuditTab.ALL && s.action != null) Actions.NAMES[s.action] ?: tab.title else tab.title
        val page = if (st.stockPage == null) st.previous.size else
            st.stockPage.coerceAtMost((stock.orEmpty().size - 1).coerceAtLeast(0) / AuditMenu.PAGE_SIZE)
        val location = "${s.x}, ${s.y}, ${s.z}" + (s.radius?.let { " · 半径 $it 格" } ?: "")
        val hasNext = if (st.stockPage == null) res.nextCursor != null else
            stock.orEmpty().size > (page + 1) * AuditMenu.PAGE_SIZE
        AuditMenu.open(player, AuditPage(tab, title, location, page + 1, res.rows, stock, hasNext,
            select = { target ->
                if (allowed(player, st)) {
                    val spec = target?.filter(s) ?: s.copy(beforeId = null)
                    runLookup(player, LookupState(spec, clickTick = st.clickTick,
                        stockPage = if (target == AuditTab.STOCK || (target == null && st.stockPage != null)) 0 else null))
                }
            },
            turn = { direction ->
                if (allowed(player, st)) {
                    if (st.stockPage != null) runLookup(player, LookupState(s, clickTick = st.clickTick, stockPage = page + direction))
                    else if (direction > 0) pageNext(player)
                    else if (st.previous.isNotEmpty()) runLookup(player, LookupState(
                        s.copy(beforeId = st.previous.last()), clickTick = st.clickTick, previous = st.previous.dropLast(1)))
                }
            }
        ))
    }


    /** 文字模式：结果按行发到聊天（`--text` 时退回这里）。 */
    private fun renderText(player: ServerPlayer, res: InspectorDb.QueryResult, label: String) {
        if (res.rows.isEmpty()) {
            Msg.info(player, "$label：没有记录")
            return
        }
        Msg.info(player, "===== $label =====")
        for (row in res.rows) {
            player.sendSystemMessage(AuditMenu.formatRow(row))
        }
        if (res.nextCursor != null) {
            player.sendSystemMessage(
                Msg.prefix().append(Text.legacy("&8[&b下一页 &7→&8](run:/inspect page \"&7查看下一页\")"))
            )
        }
    }

    // ---------- 命令 ----------

    override fun registerCommands(dispatcher: CommandDispatcher<CommandSourceStack>) {
        // 三个别名各自容错：整合包里撞名只跳过这一个，不连累另外两个
        guarded("inspect") { registerInspectorCommand(dispatcher, "inspect") }
        guarded("coi") { registerInspectorCommand(dispatcher, "coi") }
        guarded("ins") { registerInspectorCommand(dispatcher, "ins") }
    }

    /**
     * 单条命令注册的容错包装。
     *
     * 内核（PluginRegistry）只按**模块**容错 —— 这里若抛异常，
     * 同一模块后面的命令会一起注册不上。整合包里同名命令很常见，必须逐条隔离。
     */
    private inline fun guarded(name: String, block: () -> Unit) {
        runCatching(block).onFailure {
            VoidkitCore.LOG.warn("[CMD] /{} 注册失败，已跳过：{}", name, it.message)
        }
    }

    private fun registerInspectorCommand(dispatcher: CommandDispatcher<CommandSourceStack>, name: String) {
        // 查询类权限：给版主就能查，但**不动数据、不改世界**
        val view = { s: CommandSourceStack -> VoidkitServices.permission().has(s, NODE_VIEW) }
        // 回滚会改世界
        val rollback = { s: CommandSourceStack -> VoidkitServices.permission().has(s, NODE_ROLLBACK) }
        // 清库会删历史记录
        val purge = { s: CommandSourceStack -> VoidkitServices.permission().has(s, NODE_PURGE) }
        dispatcher.register(
            Commands.literal(name)
                .requires(view)
                .executes { toggle(it.source) }
                .then(Commands.literal("on").executes { setMode(it.source, true) })
                .then(Commands.literal("off").executes { setMode(it.source, false) })
                .then(Commands.literal("here").executes { inspectHere(it.source) })
                .then(
                    Commands.literal("lookup")
                        .then(Commands.argument("filters", StringArgumentType.greedyString())
                            .executes { lookup(it.source, StringArgumentType.getString(it, "filters")) })
                )
                .then(Commands.literal("page").executes { page(it.source) })
                .then(Commands.literal("status").executes { status(it.source) })
                .then(
                    Commands.literal("purge")
                        .requires(purge)
                        .then(Commands.argument("days", IntegerArgumentType.integer(1))
                            .executes { purge(it.source, IntegerArgumentType.getInteger(it, "days")) })
                )
                .then(
                    Commands.literal("preview")
                        .requires(rollback)
                        .then(Commands.argument("filters", StringArgumentType.greedyString())
                            .executes { previewRollback(it.source, StringArgumentType.getString(it, "filters")) })
                )
                .then(
                    Commands.literal("rollback")
                        .requires(rollback)
                        .then(Commands.argument("filters", StringArgumentType.greedyString())
                            .executes { rollback(it.source, StringArgumentType.getString(it, "filters")) })
                )
                .then(
                    Commands.literal("chain")
                        .then(Commands.argument("player", StringArgumentType.word())
                            .executes { chain(it.source, StringArgumentType.getString(it, "player"), "") })
                        .then(Commands.argument("player", StringArgumentType.word())
                            .then(Commands.argument("filters", StringArgumentType.greedyString())
                                .executes { chain(it.source, StringArgumentType.getString(it, "player"), StringArgumentType.getString(it, "filters")) }))
                )
        )
    }

    private fun toggle(source: CommandSourceStack): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        if (inspecting.remove(player.uuid)) {
            Msg.ok(player, "检查模式已关闭")
        } else {
            inspecting.add(player.uuid)
            Msg.ok(player, "检查模式已开启，点击方块查历史。用 /coi off 恢复开箱，关箱后对准容器输入 /coi here 查存取。")
        }
        return 1
    }

    private fun setMode(source: CommandSourceStack, on: Boolean): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        if (on) {
            inspecting.add(player.uuid)
            Msg.ok(player, "检查模式已开启，点击方块查历史。用 /coi off 恢复开箱，关箱后对准容器输入 /coi here 查存取。")
        } else {
            inspecting.remove(player.uuid)
            Msg.ok(player, "检查模式已关闭")
        }
        return 1
    }

    private fun inspectHere(source: CommandSourceStack): Int {
        // 无玩家实体（控制台 / RCON / 命令方块）时给出明确提示。
        // 原来直接 `return 0` 静默失败，玩家在命令方块里用会以为命令坏了。
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        val hit = player.pick(20.0, 0f, false)
        if (hit is BlockHitResult && hit.type == net.minecraft.world.phys.HitResult.Type.BLOCK) {
            inspectBlock(player, hit.blockPos)
            return 1
        }
        Msg.err(player, "没有对准方块")
        return 0
    }

    private fun center(player: ServerPlayer): InspectorQueryParser.Center {
        val pos = player.blockPosition()
        return InspectorQueryParser.Center(dim(player.level()), pos.x, pos.y, pos.z)
    }

    private fun lookup(source: CommandSourceStack, args: String): Int {
        val player = source.player
        val parsed = try {
            InspectorQueryParser.command(args, player?.let(::center))
        } catch (e: IllegalArgumentException) {
            Msg.err(source, e.message ?: "查询参数无效")
            return 0
        }
        val spec = parsed.spec
        if (player != null) {
            val query = if (parsed.text) spec else spec.copy(limit = minOf(spec.limit, AuditMenu.PAGE_SIZE))
            runLookup(player, LookupState(query, gui = !parsed.text))
            return 1
        }
        val store = db ?: run { Msg.err(source, "数据库未就绪"); return 0 }
        val server = source.server
        store.queryAsync(spec).whenComplete { result, error ->
            server.execute {
                if (db !== store || VoidkitServer.get() !== server) return@execute
                if (error != null) {
                    Msg.err(source, "查询失败")
                    return@execute
                }
                Msg.info(source, "查询结果 ${spec.world} 共 ${result.rows.size} 条")
                for (row in result.rows) source.sendSuccess({ AuditMenu.formatRow(row, console = true) }, false)
                if (result.nextCursor != null) Msg.info(source, "仍有更多记录，请缩小范围或增加 p:条数（最多 100）")
            }
        }
        return 1
    }

    private fun page(source: CommandSourceStack): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        pageNext(player)
        return 1
    }

    /** 翻到下一页：沿用上次查询的 spec + 当前游标，按上次的 GUI/文字模式重新渲染。 */
    private fun pageNext(player: ServerPlayer): Boolean {
        val st = lookups[player.uuid] ?: run { Msg.err(player, "先执行一次 /inspect lookup 或 /inspect here"); return false }
        val cursor = st.cursor ?: run { Msg.info(player, "没有下一页了"); return false }
        if (!allowed(player, st)) return false
        val next = st.spec.copy(beforeId = cursor)
        runLookup(player, LookupState(next, st.gui, st.clickTick, st.previous + st.spec.beforeId))
        return true
    }

    private fun status(source: CommandSourceStack): Int {
        val cfg = InspectorStore.config
        val stats = db?.stats() ?: emptyMap()
        Msg.info(source, "===== 审计状态 =====")
        Msg.info(source, "记录：玩家=${on(cfg.logPlayer)} 自动化=${on(cfg.logAutomation)} 自然=${on(cfg.logNatural)} 容器=${on(cfg.logContainers)} 击杀=${on(cfg.logKills)}")
        Msg.info(source, "保留 ${cfg.retentionDays} 天 | 数据库 ${cfg.databaseFile}")
        Msg.info(source, "已入队 ${stats["queued"] ?: 0} | 已落库 ${stats["written"] ?: 0} | 丢弃 ${stats["dropped"] ?: 0} | 待写 ${stats["pending"] ?: 0}")
        Msg.info(source, "检查模式玩家：${inspecting.size}")
        return 1
    }

    private fun purge(source: CommandSourceStack, days: Int): Int {
        db?.schedulePurge(System.currentTimeMillis() - days * 86_400_000L)
        Msg.ok(source, "已提交清理任务：删除 $days 天前的记录（后台执行）")
        return 1
    }

    private fun on(b: Boolean): String = if (b) "开" else "关"

    // ---------- 因果链聚类（issue #8 第 3 层：破坏链识别与整链回滚） ----------

    /** 链查询的默认时间窗：1 小时。 */
    private val DEFAULT_CHAIN_WINDOW_MS = 3_600_000L

    /**
     * `/inspect chain <玩家> [t:时间]`：把该玩家时间窗内的操作按
     * 「同一玩家 + 邻近区域 + 连续时间段」聚成操作链并列出，附整链回滚提示。
     */
    private fun chain(source: CommandSourceStack, target: String, filters: String): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        val cfg = InspectorStore.config
        val windowMs = try {
            InspectorQueryParser.chainWindow(filters, DEFAULT_CHAIN_WINDOW_MS)
        } catch (e: IllegalArgumentException) {
            Msg.err(source, e.message ?: "时间窗无效")
            return 0
        }
        val spec = InspectorDb.QuerySpec(
            world = dim(player.level()),
            actor = target,
            since = System.currentTimeMillis() - windowMs,
            limit = 500,
        )
        Msg.info(player, "正在聚类操作链…")
        fetchAll(spec, cfg.maxRollbackEvents) { rows, error ->
            if (error != null) {
                Msg.err(player, "读取失败：$error")
                return@fetchAll
            }
            if (rows.isEmpty()) {
                Msg.info(player, "时间窗内没有 $target 的记录")
                return@fetchAll
            }
            val chains = ChainCluster.cluster(rows, cfg.chainIdleMinutes, cfg.chainRadiusBlocks)
            val fmt = SimpleDateFormat("MM-dd HH:mm:ss")
            Msg.info(player, "===== $target 的操作链（共 ${chains.size} 条，时间窗 ${describeWindow(windowMs)}）=====")
            for (c in chains) {
                Msg.info(player, "#${c.id} ${fmt.format(Date(c.startTime))} ~ ${fmt.format(Date(c.endTime))} · ${c.eventCount} 事件 · ${c.blockCount} 方块 · 中心 @ ${c.centerX}, ${c.centerY}, ${c.centerZ}")
                Msg.info(player, "    ${c.summary()}")
                Msg.info(player, "    整链回滚：/inspect rollback chain:$target:${c.id} t:${describeWindow(windowMs)}")
            }
        }
        return 1
    }

    /** 把毫秒窗还原成 t: 参数（分钟取整，不整除退到秒），保证链列表与回滚提示能互相照抄。 */
    private fun describeWindow(ms: Long): String =
        if (ms > 0 && ms % 60_000L == 0L) "${ms / 60_000L}m" else "${ms / 1000L}s"

    /** 链回滚只接受链标识和可选时间窗。 */
    private class ChainRef(val target: String, val chainId: Int, val windowMs: Long, val includeMachines: Boolean)

    /** 解析链回滚参数。格式不对时给出提示并返回 null。 */
    private fun parseChainRef(player: ServerPlayer, args: String): ChainRef? {
        val parts = args.trim().split(Regex("\\s+"), limit = 2)
        val ref = parts.first().removePrefix("chain:").split(':')
        val id = ref.getOrNull(1)?.toIntOrNull()
        if (ref.size != 2 || ref.first().isBlank() || id == null || id < 1) {
            Msg.err(player, "链回滚格式：chain:<玩家>:<链id> [t:时间窗]")
            return null
        }
        return try {
            val window = InspectorQueryParser.chainWindow(parts.getOrElse(1) { "" }, DEFAULT_CHAIN_WINDOW_MS)
            ChainRef(ref.first(), id, window, false)
        } catch (e: IllegalArgumentException) {
            Msg.err(player, e.message ?: "链回滚参数无效")
            null
        }
    }

    /** 预览指纹：与普通回滚同思路，链回滚以「玩家 + 链 id + 时间窗」定位那批数据。 */
    private fun chainKey(player: ServerPlayer, ref: ChainRef): String =
        "chain=${ref.target}:${ref.chainId}|w=${dim(player.level())}|t=${ref.windowMs}|im=${ref.includeMachines}"

    private fun previewChainRollback(player: ServerPlayer, args: String): Int {
        val cfg = InspectorStore.config
        val ref = parseChainRef(player, args) ?: return 0
        val spec = InspectorDb.QuerySpec(
            world = dim(player.level()),
            actor = ref.target,
            since = System.currentTimeMillis() - ref.windowMs,
            limit = 500,
        )
        Msg.info(player, "正在读取审计记录…")
        fetchAll(spec, cfg.maxRollbackEvents) { rows, error ->
            if (error != null) {
                Msg.err(player, "读取失败：$error")
                return@fetchAll
            }
            val chain = ChainCluster.cluster(rows, cfg.chainIdleMinutes, cfg.chainRadiusBlocks)
                .firstOrNull { it.id == ref.chainId }
            if (chain == null) {
                Msg.err(player, "时间窗内没有链 #${ref.chainId} —— 先 /inspect chain ${ref.target} 确认链 id 与 t: 时间窗一致")
                return@fetchAll
            }
            // 回滚要「倒序撤销」：链内事件按审计 id 从新到旧交给任务构造器
            if (chain.events.mapNotNull { it.actorUuid }.distinct().size > 1) {
                Msg.err(player, "同名玩家存在多个 UUID，已阻止合并回滚")
                return@fetchAll
            }
            val job = RollbackJob.create(
                chain.events.sortedByDescending { it.id },
                ref.includeMachines,
                cfg.idSet(cfg.rollbackMachineNamespaces),
                cfg.rollbackBlocksPerSecond,
                chain.world,
            )
            val key = chainKey(player, ref)
            val audit = ChainAudit(chain.world, chain.centerX, chain.centerY, chain.centerZ,
                "chain:${ref.target}:${ref.chainId}", chain.eventCount, Source.playerName(player))
            pendingRollback[player.uuid] = PendingRollback(key, job, System.currentTimeMillis(), audit)
            val fmt = SimpleDateFormat("MM-dd HH:mm:ss")
            val lines = ArrayList<String>()
            lines += "===== 整链回滚预览（链 #${chain.id}，${chain.eventCount} 条记录）====="
            lines += "玩家 ${chain.playerNames} ｜ ${fmt.format(Date(chain.startTime))} ~ ${fmt.format(Date(chain.endTime))} ｜ ${chain.summary()}"
            lines += "候选还原方块 ${job.previewNormal}｜清除放置 ${job.previewRemove}｜补物 ${job.previewItems} 组｜保护跳过 ${job.previewSkipped} 条"
            lines += "执行时复核坐标与状态。机器、含数据方块、过时记录受保护。"
            lines += "配置上限 ${cfg.rollbackBlocksPerSecond} 方块/秒，状态冲突将跳过。"
            if (job.previewItems > 0) lines += "注意：补物不会从取走者身上扣除，须先核实物品去向"
            lines += "确认执行：/inspect rollback chain:${ref.target}:${ref.chainId} t:${describeWindow(ref.windowMs)}${if (ref.includeMachines) " --include-machines" else ""}（${cfg.rollbackPreviewTtlSeconds} 秒内有效）"
            for (line in lines) Msg.info(player, line)
        }
        return 1
    }

    // ---------- 智能回滚（issue #8 v1：分类感知 + 预览 + 执行） ----------

    /** 预览和执行共用同一解析器，回滚仅以当前玩家位置为中心。 */
    private fun parseRollbackArgs(player: ServerPlayer, args: String): Pair<InspectorDb.QuerySpec, Boolean>? {
        return try {
            InspectorQueryParser.command(args, center(player), InspectorStore.config.maxRollbackRadius).spec to false
        } catch (e: IllegalArgumentException) {
            Msg.err(player, e.message ?: "回滚参数无效")
            null
        }
    }

    /** 预览指纹：rollback 必须带一模一样的过滤参数 + 站在原位，才能执行对应的那批预览数据。 */
    private fun rollbackKey(spec: InspectorDb.QuerySpec, args: String): String =
        "u=${spec.actor}|w=${spec.world}|p=${spec.x},${spec.y},${spec.z}|r=${spec.radius}" +
            "|args=${args.trim()}"

    private fun previewRollback(source: CommandSourceStack, args: String): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        val cfg = InspectorStore.config
        if (!cfg.rollbackEnabled) {
            Msg.err(player, "回滚功能未开启（inspector.rollbackEnabled）")
            return 0
        }
        // 整链回滚：chain:<玩家>:<链id> 开头走链路径，先聚类定位链，再复用同一套预览/执行
        pendingRollback.remove(player.uuid)
        if (args.trim().startsWith("chain:")) return previewChainRollback(player, args)
        val parsed = parseRollbackArgs(player, args) ?: return 0
        val (spec, includeMachines) = parsed
        Msg.info(player, "正在读取审计记录…")
        fetchAll(spec, cfg.maxRollbackEvents) { rows, error ->
            if (error != null) {
                Msg.err(player, "读取失败：$error")
                return@fetchAll
            }
            if (rows.isEmpty()) {
                Msg.info(player, "没有找到可回滚的记录")
                return@fetchAll
            }
            if (rows.mapNotNull { it.actorUuid }.distinct().size > 1) {
                Msg.err(player, "同名玩家存在多个 UUID，已阻止合并回滚")
                return@fetchAll
            }
            val job = RollbackJob.create(
                rows, includeMachines,
                cfg.idSet(cfg.rollbackMachineNamespaces),
                cfg.rollbackBlocksPerSecond,
                spec.world ?: "未知维度", restoreItems = args.split(Regex("\\s+")).contains("--restore-items"),
            )
            val key = rollbackKey(spec, args)
            pendingRollback[player.uuid] = PendingRollback(key, job, System.currentTimeMillis())
            val lines = ArrayList<String>()
            lines += "===== 回滚预览（${rows.size} 条记录）====="
            lines += "候选还原方块 ${job.previewNormal}｜清除放置 ${job.previewRemove}｜补物 ${job.previewItems} 组｜保护跳过 ${job.previewSkipped} 条"
            lines += "执行时复核坐标与状态。机器、含数据方块、过时记录受保护。"
            lines += "配置上限 ${cfg.rollbackBlocksPerSecond} 方块/秒，状态冲突将跳过。"
            if (job.previewItems > 0) lines += "注意：补物不会从取走者身上扣除，须先核实物品去向"
            lines += "确认执行：/inspect rollback ${args.trim()}（需站在原位，${cfg.rollbackPreviewTtlSeconds} 秒内有效）"
            for (line in lines) Msg.info(player, line)
        }
        return 1
    }

    private fun rollback(source: CommandSourceStack, args: String): Int {
        val player = source.player ?: run { Msg.err(source, "仅玩家可用"); return 0 }
        val cfg = InspectorStore.config
        if (!cfg.rollbackEnabled) {
            Msg.err(player, "回滚功能未开启（inspector.rollbackEnabled）")
            return 0
        }
        if (rollbackRun != null) {
            Msg.err(player, "已有一次回滚正在执行，等它跑完再发起下一次")
            return 0
        }
        // 撤销：/inspect rollback --undo [jobId]，缺省撤销最近一次已执行的回滚
        val trimmedArgs = args.trim()
        if (trimmedArgs == "--undo" || trimmedArgs.startsWith("--undo ")) {
            return undoRollback(player, trimmedArgs)
        }
        // 整链回滚：校验链预览的指纹后，执行预览时构造好的那条链的回滚任务
        if (args.trim().startsWith("chain:")) {
            val ref = parseChainRef(player, args) ?: return 0
            val pending = pendingRollback[player.uuid]
            if (pending == null) {
                Msg.err(player, "先执行 /inspect preview ${args.trim()} 预览，再确认执行")
                return 0
            }
            if (pending.key != chainKey(player, ref)) {
                Msg.err(player, "链参数与预览不一致 —— 请重新 preview（预览和执行必须用同一批数据）")
                return 0
            }
            val ttlMs = cfg.rollbackPreviewTtlSeconds * 1000L
            if (System.currentTimeMillis() - pending.createdAt > ttlMs) {
                pendingRollback.remove(player.uuid)
                Msg.err(player, "预览已过期，请重新 preview")
                return 0
            }
            pendingRollback.remove(player.uuid)
            val audit = pending.chainAudit
            if (audit == null) {
                Msg.err(player, "链预览数据异常（缺少审计信息），请重新 preview")
                return 0
            }
            rollbackRun = RollbackRun(
                pending.job, player.uuid, Source.playerName(player), System.currentTimeMillis(),
                audit.world, label = trimmedArgs, chainAudit = audit,
            )
            Msg.ok(player, "开始回滚链 #${ref.chainId}（每秒最多 ${cfg.rollbackBlocksPerSecond} 个操作），完成后出报告")
            return 1
        }
        val parsed = parseRollbackArgs(player, args) ?: return 0
        val (spec, includeMachines) = parsed
        val pending = pendingRollback[player.uuid]
        if (pending == null) {
            Msg.err(player, "先执行 /inspect preview ${args.trim()} 预览，再确认执行")
            return 0
        }
        if (pending.key != rollbackKey(spec, args)) {
            Msg.err(player, "过滤参数与预览不一致 —— 请重新 preview（预览和执行必须用同一批数据）")
            return 0
        }
        val ttlMs = cfg.rollbackPreviewTtlSeconds * 1000L
        if (System.currentTimeMillis() - pending.createdAt > ttlMs) {
            pendingRollback.remove(player.uuid)
            Msg.err(player, "预览已过期，请重新 preview")
            return 0
        }
        pendingRollback.remove(player.uuid)
        rollbackRun = RollbackRun(
            pending.job, player.uuid, Source.playerName(player), System.currentTimeMillis(),
            spec.world ?: "未知维度", label = trimmedArgs, includeMachines = includeMachines,
        )
        Msg.ok(player, "开始回滚（每秒最多 ${cfg.rollbackBlocksPerSecond} 个操作），完成后出报告")
        return 1
    }

    // ---------- 回滚撤销（issue #8 第 5 层：rollback --undo） ----------

    /**
     * `/inspect rollback --undo [jobId]`：把一次已执行的回滚撤销掉，恢复到「回滚前」。
     *
     * - 缺省撤销最近一次已执行的回滚，也可指定 journal id；
     * - 每个回滚只能撤销一次：journal 侧用 `UPDATE … WHERE undone=0` 原子抢占；
     * - 只允许撤销时间窗内的回滚（rollbackUndoWindowMinutes，默认 30 分钟）；
     * - 撤销走 [UndoJob]，与回滚同一套分帧推进机制。
     */
    private fun undoRollback(player: ServerPlayer, args: String): Int {
        val cfg = InspectorStore.config
        if (!cfg.rollbackUndoEnabled) {
            Msg.err(player, "回滚撤销未开启（inspector.rollbackUndoEnabled）")
            return 0
        }
        if (rollbackRun != null) {
            Msg.err(player, "已有一次回滚/撤销正在执行，等它跑完再发起下一次")
            return 0
        }
        val store = journal ?: run { Msg.err(player, "撤销日志未就绪"); return 0 }
        val rest = args.removePrefix("--undo").trim()
        val jobId = rest.toLongOrNull()
        if (rest.isNotEmpty() && jobId == null) {
            Msg.err(player, "用法：/inspect rollback --undo [jobId]（缺省撤销最近一次已执行的回滚）")
            return 0
        }
        val windowMs = cfg.rollbackUndoWindowMinutes * 60_000L
        Msg.info(player, "正在读取撤销日志…")
        store.undoRows(jobId,windowMs).whenComplete { pair, err ->
            VoidkitServer.get()?.execute {
                if (store !== journal || !enabled) return@execute
                if (err != null) {
                    Msg.err(player, "读取撤销日志失败：${err.message}")
                    return@execute
                }
                val (id, rows) = pair
                if (rows.isEmpty()) {
                    Msg.err(player, "无可安全撤销的记录。旧版日志缺少改动后快照，仅保留供核查")
                    return@execute
                }
                if (rollbackRun != null || dim(player.level()) != rows.first().world) {
                    Msg.err(player, "已有任务执行中或当前维度与回滚不符")
                    return@execute
                }
                val job = RollbackJob.create(rows,false,cfg.idSet(cfg.rollbackMachineNamespaces),
                    cfg.rollbackBlocksPerSecond,rows.first().world,true,id)
                val first = rows.first()
                rollbackRun = RollbackRun(job,player.uuid,Source.playerName(player),now(),first.world,
                    label = "undo:$id",undoEntryId = id,undoCentroid = Triple(first.x,first.y,first.z))
                Msg.ok(player,"开始撤销 #$id，状态已变化的坐标将跳过")
            }
        }
        return 1
    }

    private fun fetchAll(spec: InspectorDb.QuerySpec, cap: Int, cb: (List<InspectorDb.QueryRow>, String?) -> Unit) {
        val all = ArrayList<InspectorDb.QueryRow>()
        fun step(store: InspectorDb, cursor: Long?) {
            val page = InspectorDb.QuerySpec(
                world = spec.world, x = spec.x, y = spec.y, z = spec.z, radius = spec.radius,
                actor = spec.actor, action = spec.action, material = spec.material,
                since = spec.since, until = spec.until, limit = 500, beforeId = cursor,
            )
            store.queryAsync(page).whenComplete { res, err ->
                VoidkitServer.get()?.execute {
                    if (err != null) {
                        cb(all, err.message)
                        return@execute
                    }
                    // 查询按 id 从新到旧返回，直接顺序追加即为「倒序撤销」要的次序
                    all += res.rows
                    if (res.nextCursor != null && all.size < cap) {
                        step(store, res.nextCursor)
                    } else {
                        if (all.size > cap || res.nextCursor != null) cb(emptyList(),"记录超过上限，请缩小时间窗或范围")
                    else cb(all, null)
                    }
                }
            }
        }
        val store = db
        if (store == null) {
            cb(emptyList(), "数据库未就绪")
            return
        }
        step(store, null)
    }

    // ---------- API ----------

    override fun registerApi(router: ApiRouter) {
        router.get("/api/inspector") { _ ->
            val cfg = InspectorStore.config
            val stats = db?.stats() ?: emptyMap()
            ApiJson.obj(
                "ok", true,
                "enabled", enabled,
                "logPlayer", cfg.logPlayer,
                "logAutomation", cfg.logAutomation,
                "logNatural", cfg.logNatural,
                "logContainers", cfg.logContainers,
                "logKills", cfg.logKills,
                "retentionDays", cfg.retentionDays,
                "queued", stats["queued"] ?: 0,
                "written", stats["written"] ?: 0,
                "dropped", stats["dropped"] ?: 0,
                "pending", stats["pending"] ?: 0,
                "inspecting", inspecting.size,
            )
        }

        // 面板查询：GET /api/inspector/lookup?world=&x=&y=&z=&r=&actor=&action=&material=&limit=
        router.get("/api/inspector/lookup") { req ->
            val store = db ?: return@get ApiJson.obj("ok", false, "error", "no_db")
            val spec = try {
                InspectorQueryParser.web(req.query)
            } catch (e: IllegalArgumentException) {
                return@get ApiJson.error("bad_request", e.message ?: "查询参数无效")
            }
            InspectorLookupResponse(store.queryAsync(spec))
        }
    }
}
