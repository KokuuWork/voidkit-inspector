package org.voidkit.inspector

import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.Container
import net.minecraft.world.SimpleMenuProvider
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ChestMenu
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import org.voidkit.core.util.Icons
import org.voidkit.core.util.Text
import java.text.SimpleDateFormat
import java.util.Date

/**
 * ⚠️ **1.20.1 的 GUI 文本要走 NBT `display` 标签，没有 data component。**
 *
 * 1.20.5 才引入的 `DataComponents.CUSTOM_NAME` / `ItemLORE` 在 1.20.1 根本不存在，
 * 1.21.x 的写法在这条分支上是 `Unresolved reference`。
 * 1.20.1 的等价写法是手写 `display` 子标签：
 * ```
 * {"display":{"Name":'{"text":"…"}',"Lore":['{"text":"…"}', …]}}
 * ```
 * 注意 lore 是**字符串数组**，每项 itself 是一段 JSON 文本 —— 不是嵌套对象。
 *
 * 这些图标只给**服主自己**看（检查模式下的查询结果 GUI），所以手写 NBT 完全够用；
 * 不引入额外依赖去解析 JSON 文本。
 */
private fun ItemStack.setDisplay(name: Component?, lore: List<Component>?) {
    val tag = this.tag ?: net.minecraft.nbt.CompoundTag().also { this.tag = it }
    val display = tag.getCompound("display")
    if (name != null) {
        // 1.20.1 的 Component 序列化入口是 Component.Serializer.toJson（静态方法）。
        // ⚠️ 1.21.x 换成了 ComponentSerialization / GSON codec，方法名与位置都不同，
        //    这也是 1.20.1 → 1.21.x 移植的一个坑。
        display.putString("Name", Component.Serializer.toJson(name))
    }
    if (lore != null) {
        display.put("Lore", net.minecraft.nbt.ListTag().also { list ->
            lore.forEach { list.add(net.minecraft.nbt.StringTag.valueOf(Component.Serializer.toJson(it))) }
        })
    }
    tag.put("display", display)
    this.tag = tag
}

/** 时间格式（`MM-dd HH:mm:ss`），只在游戏主线程使用，无需加锁。 */
private val TIME_FORMAT = SimpleDateFormat("MM-dd HH:mm:ss")

/**
 * 按事件类型查注册表，将翻译留给查看者的客户端。查询旧库时无需重建物品或读取其 NBT。
 * 部分存储模组的名称带有材质占位符，记录中没有该参数时留空。
 */
internal fun materialName(action: Int, material: String): MutableComponent {
    val id = ResourceLocation.tryParse(material) ?: return Component.literal(material)
    val key = try {
        when (action) {
            Actions.PLACE, Actions.BREAK, Actions.PLACE_FIRE, Actions.OPEN ->
                BuiltInRegistries.BLOCK.getOptional(id).orElse(null)?.descriptionId
            Actions.CONTAINER_PUT, Actions.CONTAINER_TAKE, Actions.DROP, Actions.PICKUP,
            Actions.STATE_BEFORE, Actions.STATE_AFTER ->
                BuiltInRegistries.ITEM.getOptional(id).orElse(null)?.descriptionId
            Actions.KILL -> BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null)?.descriptionId
            else -> null // 整链回滚与撤销存放的是操作标记。
        }
    } catch (_: RuntimeException) {
        null // 模组没有提供可用的通用名称。
    }
    if (key.isNullOrBlank()) return Component.literal(material)
    return Component.translatableWithFallback(key, material, "")
}

private fun InspectorDb.QueryRow.displayMaterial(chat: Boolean): MutableComponent {
    val name = materialName(action, material).withStyle(ChatFormatting.WHITE)
    if (!chat) return name
    return name.withStyle { style ->
        style.withClickEvent(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, material))
    }
}

internal enum class AuditTab(val title: String, val icon: String, val action: Int? = null) {
    ALL("全部记录", "book"),
    STOCK("当前库存", "chest"),
    TAKE("取出", "hopper", Actions.CONTAINER_TAKE),
    PUT("放入", "dropper", Actions.CONTAINER_PUT),
    OPEN("开箱", "tripwire_hook", Actions.OPEN),
    BREAK("破坏", "iron_pickaxe", Actions.BREAK),
    PLACE("放置", "bricks", Actions.PLACE),
    BEFORE("变化前", "red_dye", Actions.STATE_BEFORE),
    AFTER("变化后", "lime_dye", Actions.STATE_AFTER);

    fun filter(spec: InspectorDb.QuerySpec) = spec.copy(action = action, beforeId = null)
}

internal data class StockItem(val slot: Int, val id: String, val count: Int)
internal data class AuditPage(
    val tab: AuditTab, val title: String, val location: String, val number: Int,
    val rows: List<InspectorDb.QueryRow>, val stock: List<StockItem>?,
    val hasNext: Boolean,
    val select: (AuditTab?) -> Unit, val turn: (Int) -> Unit,
)

private fun actionLabel(action: Int): String = when (action) {
    Actions.CONTAINER_TAKE -> "&c取出"
    Actions.CONTAINER_PUT -> "&a放入"
    Actions.BREAK -> "&c破坏"
    Actions.PLACE -> "&a放置"
    Actions.OPEN -> "&b打开"
    else -> "&e" + (Actions.NAMES[action] ?: "未知操作")
}

private fun icon(id: String, name: Component, lore: List<Component>, amount: Int = 1): ItemStack {
    val stack = Icons.of(id).takeUnless { it.isEmpty } ?: Icons.of("minecraft:barrier")
    stack.setCount(amount.coerceIn(1, minOf(64, stack.maxStackSize.coerceAtLeast(1))))
    stack.setDisplay(name, lore)
    return stack
}

private fun button(id: String, title: String, vararg lines: String) =
    icon("minecraft:$id", Text.legacy(title), lines.map(Text::legacy))

private fun recordIcon(row: InspectorDb.QueryRow): ItemStack {
    val id = when (row.action) {
        Actions.KILL -> "minecraft:iron_sword"
        Actions.ROLLBACK -> "minecraft:clock"
        else -> row.material
    }
    val title = Text.legacy("${actionLabel(row.action)} ").append(row.displayMaterial(false))
    if (row.amount > 1 || row.slot >= 0) title.append(Text.legacy(" &e×${row.amount}"))
    val lore = mutableListOf<Component>()
    lore += Text.legacy("&a${row.actor}  &7${TIME_FORMAT.format(Date(row.time))}")
    if (row.slot >= 0) lore += Text.legacy("&7容器第 &f${row.slot + 1} &7格")
    lore += Text.legacy("&7位置  &f${row.x}, ${row.y}, ${row.z}")
    if (row.nbt != null) lore += Text.legacy("&6已记录附加数据")
    lore += Component.literal(row.material).withStyle(ChatFormatting.DARK_GRAY)
    lore += Text.legacy("&b点击发送到聊天栏")
    return icon(id, title, lore, row.amount)
}

private fun stockTitle(entry: StockItem) = Text.legacy("&b第 ${entry.slot + 1} 格  ")
    .append(materialName(Actions.CONTAINER_PUT, entry.id).withStyle(ChatFormatting.WHITE))
    .append(Text.legacy(" &e×${entry.count}"))

/** 所有图标均为展示用的全新物品，不引用容器、背包或历史物品数据。 */
private class AuditContainer(page: AuditPage) : Container {
    private val icons = Array(54) { ItemStack.EMPTY }

    init {
        for (tab in AuditTab.entries) {
            if (tab == AuditTab.STOCK && page.stock == null) continue
            val selected = page.tab == tab && page.title == tab.title
            val info = when (tab) {
                AuditTab.STOCK -> "&7可见物品占 ${page.stock?.size} 格，仅供查看"
                AuditTab.ALL -> "&7按时间倒序查看所有动作"
                AuditTab.TAKE, AuditTab.PUT -> "&7开箱到关箱的物品净变化"
                else -> "&7只看${tab.title}记录"
            }
            icons[tab.ordinal] = button(tab.icon, (if (selected) "&a✓ " else "&f") + tab.title,
                info, "&8${page.location}")
        }
        if (page.tab == AuditTab.STOCK) {
            val entries = page.stock.orEmpty().drop((page.number - 1) * AuditMenu.PAGE_SIZE).take(AuditMenu.PAGE_SIZE)
            entries.forEachIndexed { i, item ->
                icons[i + 9] = icon(item.id, stockTitle(item), listOf(Text.legacy("&7当前库存 · 只读"),
                    Component.literal(item.id).withStyle(ChatFormatting.DARK_GRAY)), item.count)
            }
            if (entries.isEmpty()) icons[22] = button("glass_bottle", "&7没有可见物品", "&7点击下方时钟刷新")
        } else {
            page.rows.forEachIndexed { index, row -> icons[9 + index] = recordIcon(row) }
            if (page.rows.isEmpty()) icons[22] = button("paper", "&7没有匹配记录",
                "&7点击上方图标切换查询类别", "&7取放记录在关箱后生成")
        }
        if (page.number > 1) icons[45] = button("arrow", "&a上一页")
        icons[47] = button("writable_book", "&b在聊天栏逐行查看", "&7显示本页，悬停物品名查看详情")
        icons[49] = button("clock", "&e刷新 · 返回第一页", "&f${page.location}", "&7上排切换分类，中间查看明细")
        if (page.hasNext) icons[51] = button("arrow", "&a下一页")
        icons[53] = button("barrier", "&c关闭")
    }

    override fun getContainerSize() = icons.size
    override fun isEmpty() = false
    override fun getItem(slot: Int) = icons.getOrNull(slot) ?: ItemStack.EMPTY
    override fun removeItem(slot: Int, amount: Int) = ItemStack.EMPTY
    override fun removeItemNoUpdate(slot: Int) = ItemStack.EMPTY
    override fun setItem(slot: Int, stack: ItemStack) = Unit
    override fun setChanged() = Unit
    override fun clearContent() = Unit
    override fun stillValid(player: Player) = true
    override fun canPlaceItem(slot: Int, stack: ItemStack) = false
}

/** 只读查询窗口。只接受普通点击，不执行原版容器的拿取、拖动或交换。 */
internal class AuditMenu(
    containerId: Int, inventory: Inventory, private val owner: ServerPlayer,
    private val page: AuditPage,
) : ChestMenu(MenuType.GENERIC_9x6, containerId, inventory, AuditContainer(page), 6) {
    override fun clicked(slotId: Int, button: Int, clickType: ClickType, player: Player) {
        if (player !== owner || clickType != ClickType.PICKUP || player.containerMenu !== this) return
        when (slotId) {
            in 0..8 -> {
                val target = AuditTab.entries[slotId]
                if (target != AuditTab.STOCK || page.stock != null) page.select(target)
            }
            in 9..44 -> line(slotId - 9)?.let { owner.sendSystemMessage(it) }
            45 -> if (page.number > 1) page.turn(-1)
            47 -> {
                owner.closeContainer()
                owner.sendSystemMessage(Text.legacy("&b${page.title} &7· ${page.location} · 第 ${page.number} 页"))
                val lines = (0 until PAGE_SIZE).mapNotNull(::line)
                if (lines.isEmpty()) owner.sendSystemMessage(Text.legacy("&7暂无内容"))
                lines.forEach { owner.sendSystemMessage(it) }
            }
            49 -> page.select(null) // 保留击杀、掉落等没有独立页签的过滤条件。
            51 -> if (page.hasNext) page.turn(1)
            53 -> owner.closeContainer()
        }
    }

    private fun line(index: Int): Component? = if (page.tab == AuditTab.STOCK) {
        page.stock?.getOrNull((page.number - 1) * PAGE_SIZE + index)?.let(::stockTitle)
    } else page.rows.getOrNull(index)?.let { formatRow(it) }

    override fun quickMoveStack(player: Player, index: Int) = ItemStack.EMPTY

    companion object {
        const val PAGE_SIZE = 36

        fun open(player: ServerPlayer, page: AuditPage) {
            player.openMenu(SimpleMenuProvider(
                { id, inventory, _ -> AuditMenu(id, inventory, player, page) },
                Text.legacy("&8${page.title}  ·  第 ${page.number} 页")
            ))
        }

        fun formatRow(row: InspectorDb.QueryRow, console: Boolean = false): Component {
            val time = TIME_FORMAT.format(Date(row.time))
            val slot = if (row.slot >= 0) "  ·  第 ${row.slot + 1} 格" else ""
            if (console) {
                val action = Actions.NAMES[row.action] ?: "未知操作"
                return Component.literal("$time  ${row.actor} $action ${row.material} ×${row.amount}  ${row.world} ${row.x}, ${row.y}, ${row.z}$slot")
            }
            val details = Component.literal("$time\n${row.x}, ${row.y}, ${row.z}$slot\n${row.material}\n点击复制 ID")
            val name = row.displayMaterial(true).withStyle { style ->
                style.withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, details))
            }
            val actorColor = if (row.source == SourceKind.PLAYER.id) "&a" else "&7"
            val count = if (row.amount > 1 || row.slot >= 0) " &e×${row.amount}" else ""
            return Text.legacy("&7$time  $actorColor${row.actor} ${actionLabel(row.action)} ")
                .append(name).append(Text.legacy(count))
        }
    }
}
