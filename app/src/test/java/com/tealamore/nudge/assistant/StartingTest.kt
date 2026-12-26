package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.Whereabouts
import com.tealamore.nudge.data.JsonFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
import java.time.Duration
import java.time.Instant

/** Starting a task without being asked, and saying whether you're home, against a fake assistant over real HTTP. */
class StartingTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeAssistant()
    private val http = AssistantClient.http()
    private var now = Instant.parse("2026-12-24T01:30:00Z")
    private var home: HomeNews? = null
    private lateinit var assistant: Assistant

    private val gym = Task("1", "Gym", 60, canStart = true)
    private val study = Task("2", "Research", 120, pick = Pick("study", 30, "study (30x2)"), canStart = true)
    private val write = Task("3", "Write", 90, pick = Pick("Write", 30, blockMinutes = 30), canStart = true)

    @Before
    fun start() {
        fake.tasks = listOf(gym, study, write)
        assistant = open()
        assistant.sync()
    }

    @After
    fun close() = fake.close()

    private fun open() = Assistant(
        saved = JsonFile(File(folder.root, "assistant.json"), AssistantState.serializer()) { AssistantState() },
        now = { now },
        home = { home },
        client = { AssistantClient(http, fake.server.url("/"), fake.key) }
    )

    private val state get() = assistant.state.value
    private val doing get() = state.questions.filter { it.kind == Kind.IN_PROGRESS }

    private fun answer(id: String, option: String, answerId: String = "a-$option") =
        assistant.answer(id, Answer(answerId, option, answeredAt = now))

    @Test
    fun `starting one shows it at once and names it exactly`() {
        assistant.start("s1", study)
        assertEquals("Doing: study", doing.single().text)
        assertEquals("s1", state.doing(study)?.id)
        assertNull(state.doing(gym))
        assistant.sync()
        val sent = fake.started.getValue("s1")
        assertEquals(listOf("2", "study (30x2)", null, now), listOf(sent.taskGid, sent.subtask, sent.blockMinutes, sent.startedAt))
        assertEquals("the assistant's own words now", "Doing: Research", doing.single().text)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `a block sends its minutes, and Done completes the same one`() {
        assistant.start("s1", write)
        assistant.sync()
        assertEquals(30, fake.started.getValue("s1").blockMinutes)
        answer("s1", "completed")
        assertEquals("gone at once", listOf(gym, study), state.list?.tasks)
        assertEquals("a-completed", state.undo?.completionId)
        assistant.sync()
        assertEquals(listOf("s1" to "completed"), fake.answers.map { it.first to it.second.option })
        assertTrue(doing.isEmpty())
    }

    @Test
    fun `with the PC off it's all on the phone, and goes in order later`() {
        fake.dropNext = 1000
        assistant.start("s1", gym)
        assistant.sync()
        assertEquals("Doing: Gym", doing.single().text)
        val startedAt = now
        now += Duration.ofMinutes(50)
        assistant = open()   // the phone restarts meanwhile
        assertEquals("s1", state.doing(gym)?.id)
        answer("s1", "completed")
        assertTrue(doing.isEmpty() && gym !in state.list!!.tasks)
        assistant.sync()
        assertFalse("and it isn't back because of an old list", gym in state.list!!.tasks)
        fake.dropNext = 0
        assistant.sync()
        assertEquals(startedAt, fake.started.getValue("s1").startedAt)
        assertEquals(now, fake.answers.single().second.answeredAt)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `a reply that gets lost starts it once`() {
        fake.loseNextReply = true
        assistant.start("s1", gym)
        assertTrue(assistant.sync())
        assertEquals("s1", doing.single().id)
        fake.dropNext = 0
        assistant.sync()
        assertEquals(1, fake.started.size)
        assertEquals("s1", doing.single().id)
    }

    @Test
    fun `a second tap changes nothing, and another task takes its place`() {
        assistant.start("s1", gym)
        assistant.start("s2", gym)
        assertEquals("s1", doing.single().id)
        assertEquals(1, state.unsent.size)
        assistant.start("s3", study)
        assertEquals("s3", doing.single().id)
        assistant.sync()
        assertEquals(listOf("s1", "s3"), fake.started.keys.toList())
        assertEquals("s3", doing.single().id)
    }

    @Test
    fun `what it was asking makes way, but not a deadline`() {
        fake.ask("nudge")
        fake.ask("bill", "deadline", "completed", "snooze")
        assistant.sync()
        assistant.start("s1", gym)
        assertEquals(setOf("bill", "s1"), state.questions.map { it.id }.toSet())
        assertEquals("the quiet one comes last", "s1", state.questions.last().id)
        assistant.sync()
        assertEquals(setOf("bill", "s1"), state.questions.map { it.id }.toSet())
    }

    @Test
    fun `one that can't be started goes away and says so, and nothing after it waits`() {
        fake.tasks = listOf(study)   // done in Asana meanwhile
        assistant.start("s1", gym)
        assistant.complete("c1", study)
        assistant.sync()
        assertTrue(doing.isEmpty() && state.unsent.isEmpty())
        assertEquals("Gym", state.notStarted)
        assertEquals(setOf("c1"), fake.completed.keys)
        fake.tasks = listOf(write)
        assistant.start("s2", write)
        assertNull("the next one clears it", state.notStarted)
    }

    @Test
    fun `done with one that never got started still counts`() {
        assistant.start("s1", gym)
        answer("s1", "completed")
        fake.knowsHomeAndStarts = false   // the assistant went back to an older version
        assistant.sync()
        assertNull("it's done, so there's nothing to say", state.notStarted)
        assertEquals("1", fake.completed.getValue("a-completed").taskGid)
        assertTrue(state.unsent.isEmpty())
    }

    @Test
    fun `starting one in a game is the break, also before the assistant knows`() {
        fake.session = Session("g1", "game", SessionState.PLAYING, ringAt = now + Duration.ofMinutes(20), ringQuestionId = "ring-1", snoozesLeft = 2)
        assistant.sync()
        assertNotNull(state.nextRing)
        fake.dropNext = 1000
        assistant.start("s1", gym)
        assertEquals("Paused for Gym", doing.single().text)
        assertNull(state.nextRing)
        assertTrue(assistant.sync())
        assertNull(state.nextRing)
        fake.dropNext = 0
        assistant.sync()
        assertEquals(SessionState.PAUSED, state.session?.state)
        assertNull(state.nextRing)
        assertEquals("s1", doing.single().id)
    }

    @Test
    fun `a game's word from before you started doesn't bring its ring back`() {
        fake.session = Session("g1", "game", SessionState.PLAYING, ringAt = now + Duration.ofMinutes(20), ringQuestionId = "ring-1")
        assistant.sync()
        fake.afterList = {
            fake.afterList = {}
            assistant.start("s1", gym)   // while its answer is on the way
        }
        assistant.sync()
        assertNull(state.nextRing)
        assertEquals("s1", doing.single().id)
    }

    // ---- Home or out ----

    private fun news(atHome: Boolean?) = HomeNews(Whereabouts(atHome, now), now)

    @Test
    fun `it hears only home or out, once, and again after 2 hours`() {
        assertFalse("nothing is said before you've set it", assistant.homeIsNews)
        home = news(true)
        assertTrue(assistant.homeIsNews)
        repeat(3) { assistant.sync() }
        assertEquals("""{"at_home":true,"since":"2026-12-24T01:30:00Z"}""", fake.home.single())
        now += Duration.ofMinutes(119)
        home = home!!.copy(checkedAt = now)
        assertFalse(assistant.homeIsNews)
        now += Duration.ofMinutes(1)
        home = home!!.copy(checkedAt = now)
        assistant.sync()
        assertEquals("still since the same time", 1, fake.home.distinct().size)
        assertEquals(2, fake.home.size)
        home = news(false)
        assistant.sync()
        assertEquals("""{"at_home":false,"since":"2026-12-24T03:30:00Z"}""", fake.home.last())
        assertEquals(setOf("at_home", "since"), Json.parseToJsonElement(fake.home.last()).jsonObject.keys)
    }

    @Test
    fun `a phone that can't make sure of it any more goes quiet`() {
        home = news(false)
        assistant.sync()
        now += Duration.ofDays(2)
        assertFalse(assistant.homeIsNews)
        assistant.sync()
        assertEquals(1, fake.home.size)
        home = news(null)
        assistant.sync()
        assertTrue("null is said, not left out: ${fake.home.last()}", "\"at_home\":null" in fake.home.last())
    }

    @Test
    fun `it's told once it can be reached, and another assistant hears it anew`() {
        fake.dropNext = 1000
        home = news(false)
        assertTrue(assistant.sync())
        assertTrue(assistant.homeIsNews && fake.home.isEmpty())
        fake.dropNext = 0
        assistant.sync()
        assertEquals(1, fake.home.size)
        assistant.forget()
        assistant.sync()
        assertEquals(2, fake.home.size)
    }

    @Test
    fun `an older assistant doesn't know the call, and everything else still works`() {
        fake.knowsHomeAndStarts = false
        home = news(false)
        assertFalse(assistant.sync())
        assertEquals(Link.OK, state.link)
        assertEquals(3, state.list?.tasks?.size)
    }
}
