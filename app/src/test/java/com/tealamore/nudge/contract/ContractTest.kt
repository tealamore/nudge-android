package com.tealamore.nudge.contract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The examples from the spec's contract, read and written as they stand there. */
class ContractTest {

    @Test
    fun `reads the question from the spec`() {
        val question = ContractJson.decodeFromString<Question>(
            """
            {
              "id": "q1", "kind": "nudge", "status": "open", "session_id": null, "alert": "normal",
              "text": "Nothing crossed off since 1:30. Study for 30 minutes?",
              "options": [{"id": "doing", "label": "Doing it"}],
              "tasks": [{
                "gid": "1201", "name": "Research", "minutes": 120, "minutes_done": 30,
                "due_on": "2026-12-24", "first_due_on": "2026-12-23", "self_running": false,
                "subtasks": ["study (30x2)", "read (30)"],
                "pick": {"label": "study", "minutes": 30, "subtask": "study (30x2)", "block_minutes": null}
              }],
              "changes": [{"id": "c1", "kind": "bumped", "task_gid": "1201", "name": "Research",
                           "from": "2026-12-23", "to": "2026-12-24"}],
              "allow_text": false, "reasons": [], "created_at": "2026-12-24T01:10:00Z",
              "expires_at": null, "something_new": {"a": 1}
            }
            """
        )
        assertEquals(Kind.NUDGE, question.kind)
        assertNull(question.sessionId)
        assertEquals("study (30x2)", question.tasks.single().pick?.subtask)
        assertEquals("2026-12-23", question.tasks.single().firstDueOn)
        assertEquals("1201", question.changes.single().taskGid)
        assertEquals(Instant.parse("2026-12-24T01:10:00Z"), question.createdAt)
    }

    @Test
    fun `reads the day and its tasks, and writes a completion`() {
        val list = ContractJson.decodeFromString<TaskList>("""{"day": "2026-12-23", "tasks": [{"gid": "1", "name": "Gym"}]}""")
        assertEquals("2026-12-23", list.day)
        assertEquals("Gym", list.tasks.single().label)
        assertEquals(
            """{"id":"u","task_gid":"1201","subtask":null,"block_minutes":30,"completed_at":"2026-12-24T01:30:00Z"}""",
            ContractJson.encodeToString(Completion("u", "1201", null, 30, Instant.parse("2026-12-24T01:30:00Z")))
        )
    }

    @Test
    fun `writes an answer with the contract's names, nulls and whole seconds`() {
        val json = ContractJson.encodeToString(
            Answer("a1", Opt.OTHER, text = "Vacuum the litter room", answeredAt = Instant.parse("2026-12-24T01:11:00.987Z"))
        )
        assertTrue(json, json.contains("\"answer_id\":\"a1\""))
        assertTrue(json, json.contains("\"task_gid\":null"))
        assertTrue(json, json.contains("\"task_gids\":[]"))
        assertTrue(json, json.contains("\"answered_at\":\"2026-12-24T01:11:00Z\""))
    }
}
