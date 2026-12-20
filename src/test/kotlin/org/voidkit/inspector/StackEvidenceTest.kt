package org.voidkit.inspector

import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class StackEvidenceTest {
    private fun data(count: Int, power: Int? = null): ByteArray {
        val tag = CompoundTag()
        tag.putString("id","demo:cell")
        tag.putByte("Count",count.toByte())
        power?.let { tag.put("ForgeCaps",CompoundTag().apply {
            put("demo:energy",CompoundTag().apply { putInt("stored",it) })
        }) }
        return Nbt.encode(tag)!!
    }

    @Test fun stateIsNotAStackCount() {
        assertTrue(StackEvidence.sameKind(data(1,550),data(3,550)))
        assertFalse(StackEvidence.sameKind(data(1,550),data(1,551)))
        assertFalse(StackEvidence.sameKind(data(1,550),data(1)))
        val allow = setOf("demo:cell")
        assertTrue(StackEvidence.allowed("demo:cell",data(1),allow))
        assertFalse(StackEvidence.allowed("demo:cell",data(1),emptySet()))
        assertFalse(StackEvidence.allowed("demo:cell",data(1,550),allow))
        assertFalse(StackEvidence.allowed("demo:cell",data(1)+byteArrayOf(1),allow))
        assertFalse(StackEvidence.allowed("demo:cell",data(1).copyOf(5),allow))
    }

    @Test fun stateChangeInvalidatesOlderTake(@TempDir dir: Path) {
        val file = dir.resolve("old.db")
        fun connect() = InspectorDb(file,128,16,25,1,100).also { it.open() }
        fun event(action: Int, power: Int) = LogEvent(10,"world",2,3,4,"Alex","user",SourceKind.PLAYER,
            action,"demo:cell",1,data(1,power),"barrel",0,0)
        connect().use { assertTrue(it.offer(event(Actions.CONTAINER_TAKE,10))) }
        connect().use {
            assertTrue(it.offer(event(Actions.OPEN,10)))
            assertTrue(it.offer(event(Actions.STATE_BEFORE,10)))
            assertTrue(it.offer(event(Actions.STATE_AFTER,55)))
        }
        connect().use { db ->
            val rows = db.query(InspectorDb.QuerySpec()).rows
            assertEquals(4,rows.size)
            assertFalse(rows.single { it.action == Actions.CONTAINER_TAKE }.latest)
            assertArrayEquals(data(1,55),rows.single { it.action == Actions.STATE_AFTER }.nbt)
        }
    }
}
