package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.data.JsonFile
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread

/** The app's side of the contract against a fake assistant, over real HTTP. */
class AssistantTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeAssistant()
    private var key: String? = fake.key
    private val file by lazy { File(folder.root, "assistant.json") }
    private val http = AssistantClient.http()
    private lateinit var assistant: Assistant

    @Before
    fun start() {
        assistant = open()
    }

    @After
    fun close() = fake.close()

    private fun open() = Assistant(
        saved = JsonFile(file, AssistantState.serializer()) { AssistantState() },
        client = { key?.let { AssistantClient(http, fake.server.url("/"), it) } }
    )

    private val state get() = assistant.state.value

    private fun tap(option: String, id: String = state.questions.first().id, answerId: String = "answer-$id-$option") =
        assistant.answer(id, Answer(answerId, option, answeredAt = Instant.parse("2026-12-24T01:11:00Z")))

    @Test
    fun `shows the question the assistant is asking`() {
        fake.ask("q1")
        assertFalse(assistant.sync())
        assertEquals("q1", state.questions.firstOrNull()?.id)
        assertEquals(Link.OK, state.link)
    }

    @Test
    fun `an answer goes over, and the next question comes back`() {
        fake.ask("q1")
        assistant.sync()
        tap("not_this")
        assertTrue(state.sending)
        fake.ask("q2", "blocked_by", "shower", "tired")
        assistant.sync()
        assertEquals("not_this", fake.answers.single().second.option)
        assertEquals("q2", state.questions.firstOrNull()?.id)
        assertFalse(state.sending)
    }

    @Test
    fun `answers given while it's off are kept through a restart and sent in order`() {
        fake.ask("q1")
        assistant.sync()
        tap("not_this")
        fake.dropNext = 10
        assertTrue("it should try again later", assistant.sync())
        assertEquals(Link.UNREACHABLE, state.link)
        assertTrue(state.questions.isEmpty())

        assistant = open()
        assertEquals(1, state.unsent.size)
        fake.dropNext = 0
        fake.ask("q2")
        assistant.sync()
        tap("snooze")
        fake.dropNext = 10
        assistant.sync()
        fake.dropNext = 0
        assistant = open()
        assistant.sync()
        assertEquals(listOf("q1", "q2"), fake.answers.map { it.first })
        assertTrue(state.unsent.isEmpty())
        assertEquals(Instant.parse("2026-12-24T01:11:00Z"), fake.answers.first().second.answeredAt)
    }

    @Test
    fun `a lost reply doesn't count the answer twice`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        fake.loseNextReply = true
        assertTrue(assistant.sync())
        assertEquals("not known to have arrived", 1, state.unsent.size)
        fake.dropNext = 0
        assistant.sync()
        assertEquals(1, fake.answers.size)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `a double tap and a tap on an old question send nothing`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing", answerId = "a")
        tap("doing", id = "q1", answerId = "b")
        tap("doing", id = "long gone", answerId = "c")
        assistant.sync()
        assertEquals(1, fake.answers.size)
    }

    @Test
    fun `only a question that's new since the answer follows from it`() {
        fake.ask("wash", "workflow", "hang")
        fake.ask("bill", "deadline", "completed")
        assistant.sync()
        assistant.answer("wash", Answer("a1", "hang", answeredAt = Instant.parse("2026-12-24T01:11:00Z")))
        assistant.sync()
        assertNull("the bill was already waiting", assistant.state.value.next)
        assertNotNull(assistant.state.value.question("bill"))
        fake.ask("dry", "workflow", "folded")
        assistant.answer("bill", Answer("a2", "completed", answeredAt = Instant.parse("2026-12-24T01:11:00Z")))
        assistant.sync()
        assertEquals("dry", assistant.state.value.next)
    }

    @Test
    fun `a time that isn't one counts as no answer, and nothing crashes or gets lost`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        listOf("", "2026-12-24 00:10:00", "2026-12-24T00:10:00", "soon").forEach { time ->
            fake.broken = {
                fake.json("""{"session": null, "question": {"id": "q2", "kind": "nudge", "text": "x", "created_at": "$time"}}""")
            }
            assertTrue(time, assistant.sync())
            assertEquals(Link.UNREACHABLE, state.link)
        }
        fake.broken = null
        assistant.sync()
        assertEquals("doing", fake.answers.single().second.option)
    }

    @Test
    fun `asked to slow down, it keeps the answer for later`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        listOf(429, 408).forEach { status ->
            fake.broken = { fake.error(status, "slow_down") }
            assertTrue(assistant.sync())
            assertEquals(1, state.unsent.size)
        }
        fake.broken = null
        assistant.sync()
        assertEquals("doing", fake.answers.single().second.option)
    }

    @Test
    fun `an answer the assistant refuses is dropped and the next still goes`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        fake.questions.clear()
        fake.ask("q2")
        assistant.sync()
        assertEquals("q2", state.questions.firstOrNull()?.id)
        tap("snooze")
        assistant.sync()
        assertEquals(listOf("q2"), fake.answers.map { it.first })
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `a wrong key keeps the answers until the key is right`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        key = "wrong"
        assertFalse("trying again can't help", assistant.sync())
        assertEquals(Link.KEY_REFUSED, state.link)
        // The assistant's own names for what's wrong, because each needs another fix.
        fake.broken = { fake.error(403, "bad_host") }
        assistant.sync()
        assertEquals(Link.ADDRESS_REFUSED, state.link)
        fake.broken = { fake.error(403, "wrong_part") }
        assistant.sync()
        assertEquals(Link.KEY_OF_ANOTHER, state.link)
        fake.broken = null
        assertEquals(1, state.unsent.size)
        key = fake.key
        assistant.forget()
        assistant.sync()
        assertEquals("q1", fake.answers.single().first)
    }

    @Test
    fun `some other server at the address never loses an answer`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        listOf(
            { MockResponse().setResponseCode(404).setBody("<html>Not found</html>") },
            { MockResponse().setResponseCode(200).setBody("<html>Sign in to Wi-Fi</html>") },
            { MockResponse().setResponseCode(503) }
        ).forEach { reply ->
            fake.broken = reply
            assertTrue(assistant.sync())
            assertEquals(1, state.unsent.size)
        }
        fake.broken = null
        assistant.sync()
        assertEquals(1, fake.answers.size)
    }

    @Test
    fun `the key never follows a redirect`() {
        val other = FakeAssistant()
        other.use {
            fake.broken = { MockResponse().setResponseCode(302).setHeader("Location", other.server.url("/v1/current")) }
            assertTrue(assistant.sync())
            assertEquals(0, other.server.requestCount)
        }
    }

    @Test
    fun `a reply without an end is cut off`() {
        fake.broken = { fake.json("\"" + "x".repeat(2 * 1024 * 1024) + "\"") }
        assertTrue(assistant.sync())
        assertEquals(Link.UNREACHABLE, state.link)
    }

    @Test
    fun `with nothing set up it calls no one`() {
        key = null
        assertFalse(assistant.sync())
        assertEquals(Link.NOT_SET_UP, state.link)
        assertEquals(0, fake.server.requestCount)
    }

    @Test
    fun `a question answered while a refresh was on its way doesn't come back`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        // Two syncs at once, as when a notification button and opening the app overlap.
        listOf(thread { assistant.sync() }, thread { assistant.sync() }).forEach { it.join() }
        assertTrue(state.questions.isEmpty())
        assertEquals(1, fake.answers.size)
    }

    @Test
    fun `the saved file never holds the key`() {
        fake.ask("q1")
        assistant.sync()
        tap("doing")
        assertFalse(file.readText().contains(fake.key))
    }
}
