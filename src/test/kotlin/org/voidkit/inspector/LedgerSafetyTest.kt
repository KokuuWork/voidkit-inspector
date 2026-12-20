package org.voidkit.inspector

import java.nio.file.Path
import java.sql.DriverManager
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LedgerSafetyTest {
    @TempDir lateinit var tmp: Path
    private val file get() = tmp.resolve("inspector.db")
    private fun db() = InspectorDb(file,4096,100,50,2,100).also { it.open() }
    private fun journal() = RollbackJournal(file).also { it.open() }
    private fun sql(block: (java.sql.Statement) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite:$file").use { c -> c.createStatement().use(block) }
    }
    private fun seed(count: Int = 1) {
        db().use { d ->
            for (x in 1..count) assertTrue(d.offer(LogEvent(123,"overworld",x,64,0,"Alex","user-$x",SourceKind.PLAYER,
                Actions.BREAK,"minecraft:stone",1,null,"stone")))
        }
    }

    @Test fun pagesAndIdentitySurviveRestart() {
        seed(1003)
        db().use { d ->
            val ids = mutableListOf<Long>()
            var cursor: Long? = null
            do {
                val page = d.query(InspectorDb.QuerySpec(actor="Alex",limit=500,beforeId=cursor))
                for (r in page.rows) {
                    assertEquals("user-${r.x}",r.actorUuid)
                    ids.add(r.id)
                }
                cursor = page.nextCursor
            } while (cursor != null)
            assertEquals((1003L downTo 1L).toList(),ids)
        }
    }

    @Test fun legacySchemaIsExtendedInPlace() {
        sql { st ->
            st.execute("CREATE TABLE dimension (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE)")
            st.execute("CREATE TABLE material (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE)")
            st.execute("CREATE TABLE actor (id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL UNIQUE,uuid TEXT,kind INTEGER NOT NULL DEFAULT 0)")
            st.execute("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT,time INTEGER NOT NULL,dim INTEGER NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,actor INTEGER NOT NULL,action INTEGER NOT NULL,mat INTEGER NOT NULL,amount INTEGER NOT NULL DEFAULT 1,data BLOB,source INTEGER NOT NULL)")
            st.execute("INSERT INTO actor VALUES(4,'Alex','old',0)")
            st.execute("INSERT INTO dimension VALUES(3,'overworld')")
            st.execute("INSERT INTO material VALUES(5,'minecraft:stone')")
            st.execute("INSERT INTO events VALUES(99,1000,3,1,64,0,4,1,5,1,X'0001ff',0)")
        }
        val v1 = UndoBlockState(0,0,0,"minecraft:air",null)
        val old = journal().use { it.saveAsync(123,"Alex","overworld","v1",false,0,0,0,listOf(v1)).join() }
        seed()
        db().use { d ->
            val rows = d.query(InspectorDb.QuerySpec()).rows
            assertEquals(listOf(100L,99L),rows.map { it.id })
            assertEquals("old",rows.last().actorUuid)
            assertFalse(rows.last().latest)
            assertArrayEquals(byteArrayOf(0,1,-1),rows.last().nbt)
            journal().use { j ->
                assertTrue(j.undoRows(old,1000,500).join().second.isEmpty())
                val (id,accepted) = j.reserve(d,rows,"admin","overworld","new",null).join()
                assertTrue(id > old)
                assertEquals(listOf(100L),accepted.map { it.id })
            }
        }
        sql { st ->
            st.executeQuery("SELECT undone,actions FROM rollback_journal").use {
                assertTrue(it.next())
                assertEquals(0,it.getInt(1))
                assertArrayEquals(UndoCodec.encode(listOf(v1)),it.getBytes(2))
            }
            st.executeQuery("PRAGMA integrity_check").use { assertTrue(it.next()); assertEquals("ok",it.getString(1)) }
        }
    }

    @Test fun preparedAndUndoingStepsCannotReplayAfterRestart() {
        seed(2)
        db().use { d ->
            val rows = d.query(InspectorDb.QuerySpec()).rows
            journal().use { j ->
                val (id,accepted) = j.reserve(d,rows,"op","overworld","demo",null,100).join()
                assertEquals(2,accepted.size)
                j.finishSteps(id,false,mapOf(1L to true)).join()
            }
            journal().use { j ->
                assertTrue(j.reserve(d,rows,"op","overworld","retry",null).join().second.isEmpty())
                val (id,toUndo) = j.undoRows(null,100,200).join()
                assertEquals(1L,toUndo.single().id)
                assertEquals(1,j.reserve(d,toUndo,"op","overworld","undo",id).join().second.size)
            }
            journal().use { j -> assertTrue(j.undoRows(null,100,200).join().second.isEmpty()) }
        }
    }

    @Test fun changedEventsAndExpiredJobsFailClosed() {
        seed()
        db().use { d ->
            val row = d.query(InspectorDb.QuerySpec()).rows
            journal().use { j ->
                val id = j.reserve(d,row,"op","overworld","demo",null,100).join().first
                j.finishSteps(id,false,mapOf(1L to true)).join()
                assertThrows(Exception::class.java) { j.undoRows(id,200,301).join() }
                val snapshot = j.undoRows(id,200,300).join().second
                sql { it.execute("UPDATE events SET amount=2") }
                assertTrue(j.reserve(d,snapshot,"op","overworld","undo",id).join().second.isEmpty())
            }
        }
    }

    @Test fun malformedExistingSchemaIsNotRebuilt() {
        sql { it.execute("CREATE TABLE events(id INTEGER PRIMARY KEY,legacy TEXT)");it.execute("INSERT INTO events VALUES(42,'safe')") }
        assertThrows(Exception::class.java) { db() }
        sql { it.executeQuery("SELECT legacy FROM events WHERE id=42").use { r -> assertTrue(r.next());assertEquals("safe",r.getString(1)) } }
    }

    @Test fun malformedUndoCannotPartiallyDecode() {
        val b = UndoCodec.encode(listOf(UndoItemsInserted(0,0,0,"test",1)))
        assertTrue(UndoCodec.decode(b + byteArrayOf(1)).isEmpty())
        assertTrue(UndoCodec.decode(b.copyOf(b.size - 1)).isEmpty())
        b[8] = 100
        assertTrue(UndoCodec.decode(b).isEmpty())
    }
}
