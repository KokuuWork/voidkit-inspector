package org.voidkit.inspector

import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity
import net.minecraftforge.items.IItemHandler
import org.voidkit.core.VoidkitCore

/** 只读回调只能在服务端主线程立即使用。禁止把真实的物品栈放进查询菜单。 */
internal class AuditStorage(val owner: BlockEntity, val size: Int, val stack: (Int) -> ItemStack) {
    companion object {
        private const val MENU = "net.p3pp3rf1y.sophisticatedstorage.common.gui.StorageContainerMenu"
        private var warned = false

        private const val MEK_MENU = "mekanism.common.inventory.container.tile.MekanismTileContainer"
        private const val MEK_SLOT = "mekanism.common.inventory.container.slot.InventoryContainerSlot"

        private fun tileMenu(menu: AbstractContainerMenu) =
            generateSequence<Class<*>>(menu.javaClass) { it.superclass }.firstOrNull { it.name == MEK_MENU }

        fun matches(menu: AbstractContainerMenu) = menu.javaClass.name == MENU || tileMenu(menu) != null

        fun fromMenu(menu: AbstractContainerMenu): AuditStorage? = optional {
            val tileMenu = tileMenu(menu)
            if (tileMenu != null) {
                val tile = tileMenu.getMethod("getTileEntity").invoke(menu) as? BlockEntity ?: return@optional null
                return@optional machine(tile, menu)
            }
            if (menu.javaClass.name != MENU) return@optional null
            val type = menu.javaClass
            val owner = type.getMethod("getStorageBlockEntity").invoke(menu) as? BlockEntity ?: return@optional null
            val wrapper = type.getMethod("getStorageWrapper").invoke(menu) ?: return@optional null
            fromBlock(owner, wrapper)
        }

        /** 只查看单个物理容器。未生成战利品的箱子不能调用 getItem。 */
        fun current(owner: BlockEntity): AuditStorage? {
            val id = Nbt.blockId(owner.blockState)
            if (owner is RandomizableContainerBlockEntity && (RollbackJob.isStorage(owner.blockState) ||
                (id.startsWith("farmersdelight:") && id.endsWith("_cabinet")) || id.startsWith("ironchest:"))) {
                if (owner.saveWithoutMetadata().contains("LootTable")) return null
                return AuditStorage(owner, owner.containerSize, owner::getItem)
            }
            return optional { machine(owner, null) ?: fromBlock(owner, null) }
        }

        /** 仅处理已验证的本地机器槽位，不包含升级、虚拟槽、化学品槽或能量网络。 */
        private fun machine(tile: BlockEntity, menu: AbstractContainerMenu?): AuditStorage? {
            val size = when (Nbt.blockId(tile.blockState)) {
                "mekanism:metallurgic_infuser" -> 4
                "mekanism:basic_energy_cube" -> 2
                else -> return null
            }
            if (tile.isRemoved || !tile.javaClass.name.startsWith("mekanism.common.tile.")) return null
            val getter = tile.javaClass.getMethod("getInventorySlots", net.minecraft.core.Direction::class.java)
            val slots = getter.invoke(tile, null as Any?) as? List<*> ?: return null
            if (slots.size != size || slots.any { it == null }) return null
            val api = Class.forName("mekanism.api.inventory.IInventorySlot", false, tile.javaClass.classLoader)
            if (!slots.all { api.isInstance(it) }) return null
            if (menu != null) {
                val seen = mutableSetOf<Int>()
                for (slot in menu.slots) {
                    if (slot.javaClass.name != MEK_SLOT) continue
                    val binding = slot.javaClass.getMethod("getInventorySlot").invoke(slot)
                    val index = slots.indexOfFirst { it === binding }
                    if (index < 0 || !seen.add(index)) return null
                }
                if (seen.size != size) return null
            }
            val getStack = api.getMethod("getStack")
            val items = slots.map { getStack.invoke(it) as? ItemStack ?: return null }
            return AuditStorage(tile, size, items::get)
        }

        /** 精妙存储的菜单槽位由包装器管理，不能把升级槽、玩家背包算进来。 */
        private fun fromBlock(owner: BlockEntity, expected: Any?): AuditStorage? {
            if (owner.isRemoved || !Nbt.blockId(owner.blockState).startsWith("sophisticatedstorage:")) return null
            val state = owner.blockState
            if (state.values.any { (property, value) ->
                property.name == "type" && value is net.minecraft.world.level.block.state.properties.ChestType &&
                    value != net.minecraft.world.level.block.state.properties.ChestType.SINGLE
            }) return null
            val wrapper = owner.javaClass.getMethod("getStorageWrapper").invoke(owner) ?: return null
            if (expected != null && expected !== wrapper) return null
            val handler = wrapper.javaClass.getMethod("getInventoryHandler").invoke(wrapper) as? IItemHandler ?: return null
            val size = handler.slots
            if (size !in 1..512) return null
            return AuditStorage(owner, size, handler::getStackInSlot)
        }

        private inline fun optional(resolve: () -> AuditStorage?): AuditStorage? {
            return try {
                resolve()
            } catch (ex: ReflectiveOperationException) {
                if (!warned) VoidkitCore.LOG.warn("模组库存接口不可用，跳过容器读取：{}", ex.toString())
                warned = true
                null
            }
        }
    }
}
