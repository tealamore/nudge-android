package com.tealamore.nudge.data

import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.breaks.Chore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JsonFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun open(file: File) = JsonFile(file, BreakState.serializer()) { BreakState() }

    @Test
    fun `what was written is there after a restart`() {
        val file = File(folder.root, "deeper/breaks.json")
        val state = BreakState(chores = listOf(Chore("1", "Laundry", 10)))
        open(file).write(state)
        assertEquals(state, open(file).read())
    }

    @Test
    fun `no file yet means the default`() {
        assertEquals(BreakState(), open(File(folder.root, "none.json")).read())
    }

    @Test
    fun `a damaged file is set aside, not fatal`() {
        val file = folder.newFile("breaks.json").apply { writeText("{\"chores\": [") }
        assertEquals(BreakState(), open(file).read())
        assertTrue(File(file.path + ".bad").exists())
    }

    @Test
    fun `a field from a newer version is skipped`() {
        val file = folder.newFile("breaks.json").apply { writeText("""{"chores":[{"id":"1","name":"Gym"}],"new_thing":1}""") }
        assertEquals("Gym", open(file).read().chores.single().name)
    }
}
