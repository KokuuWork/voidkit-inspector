package org.voidkit.inspector

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class InspectorQueryParserTest {
    private val parser = InspectorQueryParser
    private val here = InspectorQueryParser.Center("minecraft:overworld", 1, 64, -2)

    @Test fun menuFiltersKeepLocationAndClearCursor() {
        val original = parser.command("u:Alex r:8 t:1h a:take", here).spec.copy(beforeId = 45L)
        assertEquals(9, AuditTab.entries.size)
        assertEquals(AuditTab.STOCK, AuditTab.entries[1])
        assertEquals(original.copy(action = Actions.CONTAINER_PUT, beforeId = null), AuditTab.entries[3].filter(original))
        assertEquals(original.copy(action = null, beforeId = null), AuditTab.ALL.filter(original))
        assertEquals(Actions.CONTAINER_TAKE, AuditTab.entries[2].action)
    }

    @Test fun openIsDistinctFromMovingItems() {
        assertEquals(Actions.OPEN, parser.command("a:open", here).spec.action)
        assertEquals(Actions.OPEN, parser.web(mapOf("action" to "open")).action)
        assertEquals(Actions.OPEN, parser.web(mapOf("action" to Actions.OPEN.toString())).action)
        assertNotEquals(Actions.CONTAINER_TAKE, Actions.OPEN)
        assertNotEquals(Actions.CONTAINER_PUT, Actions.OPEN)
        assertEquals(Actions.PLACE, parser.web(mapOf("action" to "0")).action)
    }

    @Test fun invalidInputNeverDropsFilters() {
        for (args in listOf("a:opne", "a:9999", "x:0", "r:0", "r:201", "t:1q", "t:0",
            "t:99999999999999999d", "u:", "b:未知", "a:open action:take", "i:stone b:dirt",
            "bad", "--txt", "--restore-items", "a:place typo:x", "p:101", "--text --text")) {
            assertThrows(IllegalArgumentException::class.java, { parser.command(args, here) }, args)
        }
    }

    @Test fun consoleRequiresExplicitCenterAndUsesText() {
        for (args in listOf("--text", "u:Alice", "w:minecraft:overworld x:1 y:64", "r:1")) {
            assertThrows(IllegalArgumentException::class.java) { parser.command(args, null) }
        }
        val result = parser.command("world:minecraft:overworld x:1 y:64 z:-2 a:open r:2", null)
        assertTrue(result.text)
        assertEquals(-2, result.spec.z)
        assertEquals(2, result.spec.radius)
        assertFalse(parser.command("a:take", here).text)
        assertTrue(parser.command("a:take --text", here).text)
    }

    @Test fun materialUsesRegistryIds() {
        for (args in listOf("b:石头", "i:stone", "block:minecraft:stone")) {
            assertEquals("minecraft:stone", parser.command(args, here).spec.material)
        }
        assertEquals("mod:some/item", parser.web(mapOf("material" to "mod:some/item")).material)
    }

    @Test fun rollbackRequiresActorTimeAndSafeScope() {
        for (args in listOf("u:A", "t:1h", "u:A t:1h a:take", "u:A t:1h --restore-items",
            "u:A t:1h a:open", "u:A t:1h a:typo", "u:A t:1h r:33", "u:A t:1h p:1",
            "u:A t:1h x:2", "u:A t:1h r:1 radius:2", "u:A t:1h --include-machines",
            "u:A t:1h --text", "u:A t:1h wat:123", "u:A t:1h t:2h")) {
            assertThrows(IllegalArgumentException::class.java, { parser.command(args, here, 32) }, args)
        }
        val spec = parser.command("u:A t:1h30m r:32 a:take --restore-items i:stone", here, 32).spec
        assertEquals(Actions.CONTAINER_TAKE, spec.action)
        assertEquals(32, spec.radius)
        assertEquals(500, spec.limit)
        assertEquals(here.world, spec.world)
        assertEquals("minecraft:stone", spec.material)
    }

    @Test fun chainInvalidTimeCannotFallBack() {
        assertEquals(42L, parser.chainWindow("", 42))
        assertEquals(5400000L, parser.chainWindow("time:1h30m", 42))
        for (args in listOf("t:bad", "t:2h t:3h", "u:test", "t:1h --include-machines", "time")) {
            assertThrows(IllegalArgumentException::class.java) { parser.chainWindow(args, 42) }
        }
    }

    @Test fun webRequiresWholeFilter() {
        for (bad in listOf("action" to "oops", "action" to "99", "material" to "", "actor" to "",
            "typo" to "hi", "limit" to "0", "world" to "", "x" to "1", "r" to "2", "z" to "bad")) {
            assertThrows(IllegalArgumentException::class.java) { parser.web(mapOf(bad)) }
        }
        assertEquals(200, parser.web(mapOf("limit" to "200")).limit)
        val point = parser.web(mapOf("world" to here.world, "x" to "1", "y" to "64", "z" to "-2"))
        assertNull(point.radius)
        assertEquals(64, point.y)
    }

    @Test fun webResponseDefersWaitingAndPreservesWireFormat() {
        val gson = Gson()
        val future = CompletableFuture<InspectorDb.QueryResult>()
        val response = InspectorLookupResponse(future)
        assertTrue(gson.toJson(response).contains("query_pending"))
        val json = CompletableFuture.supplyAsync { gson.toJson(response) }
        val row = InspectorDb.QueryRow(7L, 1L, here.world, 1, 64, -2, "Alice", null, 0,
            Actions.OPEN, "minecraft:chest", 1, byteArrayOf(1))
        future.complete(InspectorDb.QueryResult(listOf(row), 7L))
        val body = JsonParser.parseString(json.get(3, TimeUnit.SECONDS)).asJsonObject
        assertTrue(body["ok"].asBoolean)
        assertEquals(7L, body["nextCursor"].asLong)
        val result = body["rows"].asJsonArray[0].asJsonObject
        assertEquals(Actions.OPEN, result["action"].asInt)
        assertTrue(result["hasNbt"].asBoolean)
        assertFalse(result.has("nbt"))
    }
}
