package com.tealamore.nudge.assistant

import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Session
import com.tealamore.nudge.contract.SessionChore
import com.tealamore.nudge.contract.SessionState
import com.tealamore.nudge.data.JsonFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant

/** The break the assistant planned, with the PC there, asleep and back again, and a clock the test moves. */
class GamePlanTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fake = FakeAssistant()
    private val http = AssistantClient.http()
    private val start = Instant.parse("2026-12-24T01:00:00Z")
    private var now = start
    private lateinit var assistant: Assistant

    private val state get() = assistant.state.value
    private val ring get() = state.questions.firstOrNull { it.kind == Kind.TIME_UP }

    @Before
    fun startPlaying() {
        fake.session = Session(
            "s1", "game", SessionState.PLAYING, start, start.after(50), start.after(60), "ring-1", SessionChore("1", "Laundry"), 2
        )
        assistant = open()
        assistant.sync()
    }

    @After
    fun close() = fake.close()

    private fun open() = Assistant(
        saved = JsonFile(File(folder.root, "assistant.json"), AssistantState.serializer()) { AssistantState() },
        now = { now },
        client = { AssistantClient(http, fake.server.url("/"), fake.key) }
    )

    private fun Instant.after(minutes: Long) = this + Duration.ofMinutes(minutes)

    /** What the phone does when its alarm goes off. */
    private fun at(minutes: Long) {
        now = start.after(minutes)
        assistant.tick()
        if (assistant.ringIsDue) assistant.checkRing()
    }

    private fun tap(option: String) = assistant.answer(ring!!.id, Answer("a-$option-$now", option, answeredAt = now))

    private fun pcOff() {
        fake.dropNext = 1000
    }

    private fun pcBack() {
        fake.dropNext = 0
        assistant.sync()
    }

    /** The assistant's own ring, on its list. */
    private fun askTimeUp(id: String = "ring-1") = fake.ask(id, Kind.TIME_UP, Opt.DOING, Opt.SNOOZE, Opt.NOT_THIS)

    @Test
    fun `with the PC asleep it rings on time, and offers I've stopped in place of Not this`() {
        assertEquals(start.after(60), state.nextRing)
        pcOff()
        at(60)
        val ring = ring!!
        assertEquals("ring-1", ring.id)
        assertEquals(Alert.RING, ring.alert)
        assertEquals("Pause for Laundry, then come back.", ring.text)
        assertEquals(listOf(Opt.DOING, Opt.SNOOZE, Opt.STOPPED, Opt.DISMISS), ring.options.map { it.id })
        assertNull("only once", state.nextRing)
        assertEquals(1, state.questions.size)
    }

    @Test
    fun `with the PC there it shows the assistant's own question, once`() {
        askTimeUp()
        at(60)
        assertEquals(listOf(Opt.DOING, Opt.SNOOZE, Opt.NOT_THIS), ring!!.options.map { it.id })
        assertNull(state.nextRing)
        at(61)
        assertEquals(1, state.questions.size)
    }

    @Test
    fun `it doesn't ring when the assistant says that you've closed the game`() {
        fake.session = fake.session!!.copy(state = SessionState.CLOSED)
        at(60)
        assertNull(ring)
        assertNull(state.nextRing)
        assertEquals(PlanNote.GAME_CLOSED, state.plan.note)
        fake.session = fake.session!!.copy(state = SessionState.PLAYING, ringAt = start.after(65), ringQuestionId = "ring-1")
        assistant.sync()
        assertEquals("back within 10 minutes", start.after(65), state.nextRing)
        assertNull(state.plan.note)
    }

    @Test
    fun `closing the game and shutting down the PC keeps it quiet, until you're back`() {
        pcOff()
        assistant.sync()
        assistant.heard(closed = true)
        assertEquals(PlanNote.GAME_CLOSED, state.plan.note)
        assertNull(state.nextRing)
        assistant.heard(closed = false)
        assertNull(state.plan.note)
        assertEquals(start.after(60), state.nextRing)
        at(60)
        assistant.heard(closed = true)
        assertNull("it stops ringing too", ring)
        at(65)
        assertNull(state.nextRing)
    }

    @Test
    fun `it rings with a PC whose clock is a little behind`() {
        // Not on its list of what's due, but it's there when asked for.
        fake.notDue += "ring-1"
        askTimeUp()
        at(60)
        assertEquals(listOf(Opt.DOING, Opt.SNOOZE, Opt.NOT_THIS), ring!!.options.map { it.id })
        assertNull(state.nextRing)
    }

    @Test
    fun `with a PC whose clock is far behind it keeps ringing, until the PC says it's over`() {
        fake.notDue += "ring-1"
        askTimeUp()
        at(60)
        assistant.sync()
        assertEquals("the PC's clock isn't there yet", "ring-1", ring?.id)
        assertNull(state.nextRing)
        fake.notDue.clear()
        assistant.sync()
        assertEquals("ring-1", ring?.id)
        assertEquals(1, state.questions.size)
        fake.questions.clear()
        assistant.sync()
        assertNull("answered on the PC", ring)
        assertNull(state.nextRing)
    }

    @Test
    fun `closing the game ends a ring that the PC's clock isn't at yet`() {
        fake.notDue += "ring-1"
        askTimeUp()
        at(60)
        fake.session = fake.session!!.copy(state = SessionState.CLOSED)
        assistant.sync()
        assertNull(ring)
    }

    @Test
    fun `an answer to a slow PC's late list doesn't end the phone's ring`() {
        pcOff()
        at(60)
        fake.dropNext = 0
        fake.notDue += "ring-1"
        assistant.sync()
        assertEquals("ring-1", ring!!.id)
        fake.notDue.clear()
        askTimeUp()
        assistant.sync()
        assertEquals(1, state.questions.size)
        // The notification on screen still has this button.
        tap(Opt.STOPPED)
        assistant.sync()
        assertEquals(Opt.STOPPED, fake.answers.single().second.option)
    }

    @Test
    fun `a ring that's been answered or crossed off doesn't come again`() {
        at(60)
        assertNull("the assistant knows no such question any more", ring)
        assertNull(state.nextRing)
        at(61)
        assertNull(ring)
    }

    @Test
    fun `it snoozes for 15 minutes, then 5, and has no snooze left after that`() {
        pcOff()
        at(60)
        tap(Opt.SNOOZE)
        assertNull(ring)
        assertEquals(start.after(75), state.nextRing)
        at(75)
        tap(Opt.SNOOZE)
        assertEquals(start.after(80), state.nextRing)
        at(80)
        assertEquals(listOf(Opt.DOING, Opt.STOPPED, Opt.DISMISS), ring!!.options.map { it.id })
        tap(Opt.DOING)
        assertNull(state.nextRing)
        assertEquals(SessionState.PAUSED, state.session?.state)
        askTimeUp()
        fake.session = fake.session!!.copy(state = SessionState.PAUSED, ringAt = null)
        pcBack()
        assertEquals("only the answer that still counts", listOf(Opt.DOING), fake.answers.map { it.second.option })
        assertEquals(start.after(80), fake.answers.single().second.answeredAt)
        assertFalse(fake.dropNext > 0)
    }

    @Test
    fun `a ring dismissed with the PC off stays off, and the assistant hears of it`() {
        pcOff()
        at(60)
        tap(Opt.DISMISS)
        assertNull(ring)
        assertNull(state.nextRing)
        at(200)
        assertNull(ring)
        askTimeUp()
        pcBack()
        assertEquals(listOf(Opt.DISMISS), fake.answers.map { it.second.option })
    }

    @Test
    fun `with nobody there it rings once, and again only after a snooze`() {
        pcOff()
        at(60)
        tap(Opt.SNOOZE)
        at(75)
        assertEquals("ring-1", ring!!.id)
        at(80)
        assertNull("5 minutes is enough", ring)
        assertNull(state.nextRing)
        assertEquals(PlanNote.NO_ANSWER, state.plan.note)
        assertFalse(state.runsBreaks)
        fake.session = null
        pcBack()
        assertEquals("the PC being back doesn't take that away", PlanNote.NO_ANSWER, state.plan.note)
    }

    @Test
    fun `a phone that was off doesn't ring late`() {
        pcOff()
        at(66)
        assertNull(ring)
        assertNull(state.nextRing)
    }

    @Test
    fun `the heads-up comes once, and goes with the ring`() {
        assertEquals(start.after(50), GamePlan().nextTickAt(state))
        at(50)
        assertEquals(PlanNote.HEADS_UP, state.plan.note)
        assertEquals(10, state.session?.headsUpMinutes)
        assertEquals(null, GamePlan().nextTickAt(state))
        assistant.sync()
        assertEquals("it stays until the ring", PlanNote.HEADS_UP, state.plan.note)
        askTimeUp()
        at(60)
        assertNull(state.plan.note)
    }

    @Test
    fun `a length picked with no signal is a plan at once`() {
        fake.session = fake.session!!.copy(ringAt = null, headsUpAt = null, ringQuestionId = null, chore = null)
        fake.ask("q1", Kind.HOW_LONG, "60", "120", Opt.NO_PLAN)
        assistant.sync()
        assertNull(state.nextRing)
        pcOff()
        assistant.answer("q1", Answer("a1", "60", answeredAt = now))
        assistant.sync()
        assertEquals(start.after(60), state.nextRing)
        assertEquals(start.after(50), GamePlan().nextTickAt(state))
        at(60)
        assertEquals("Pause and take a break, then come back.", ring!!.text)
    }

    @Test
    fun `no plan checks in after 90 minutes, without a heads-up`() {
        fake.session = fake.session!!.copy(ringAt = null, headsUpAt = null, ringQuestionId = null)
        fake.ask("q1", Kind.HOW_LONG, "60", "120", Opt.NO_PLAN)
        assistant.sync()
        pcOff()
        assistant.answer("q1", Answer("a1", Opt.NO_PLAN, answeredAt = now))
        assertEquals(start.after(90), state.nextRing)
        assertNull(GamePlan().nextTickAt(state))
    }

    @Test
    fun `I'm working plans no ring, also with no signal`() {
        fake.session = fake.session!!.copy(kind = "video", ringAt = null, headsUpAt = null, ringQuestionId = null)
        fake.ask("q1", Kind.HOW_LONG, "60", "120", Opt.WORKING)
        assistant.sync()
        pcOff()
        assistant.answer("q1", Answer("a1", Opt.WORKING, answeredAt = now))
        assistant.sync()
        assertEquals("it's saved for later", 1, state.unsent.size)
        assertTrue(state.questions.isEmpty())
        assertNull(state.nextRing)
        at(90)
        assertNull(ring)
    }

    @Test
    fun `not this leaves the rest to the assistant`() {
        askTimeUp()
        at(60)
        tap(Opt.NOT_THIS)
        assertNull(state.nextRing)
        // Its session still has the old time while it asks what's in the way.
        assistant.sync()
        assertNull(state.nextRing)
    }

    @Test
    fun `the plan survives a restart`() {
        pcOff()
        at(60)
        assistant = open()
        assertEquals("ring-1", ring!!.id)
        tap(Opt.SNOOZE)
        assistant = open()
        assertEquals(start.after(75), state.nextRing)
    }

    @Test
    fun `the phone's own timer makes way, unless you're in the middle of a chore`() {
        val rules = BreakRules()
        val playing = rules.start(BreakState(), now)
        assertNull(rules.handOver(playing).session)
        assertNull(rules.handOver(playing).question)
        val ringing = rules.tick(playing, now.after(90))
        val chore = rules.answer(ringing, ringing.question!!.id, Answer("a1", Opt.DOING, answeredAt = now.after(91)))
        assertEquals(chore, rules.handOver(chore))
        assertTrue(state.runsBreaks)
        pcOff()
        at(60)
        tap(Opt.STOPPED)
        assertFalse("the PC is off, so the phone's timer works again", state.runsBreaks)
    }
}
