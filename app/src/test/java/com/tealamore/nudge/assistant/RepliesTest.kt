package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Activity
import com.tealamore.nudge.contract.AnswerReply
import com.tealamore.nudge.contract.CompletionReply
import com.tealamore.nudge.contract.ContractJson
import com.tealamore.nudge.contract.CopyReply
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.ErrorReply
import com.tealamore.nudge.contract.FreeReply
import com.tealamore.nudge.contract.HouseStatus
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.NewTaskReply
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.QuestionList
import com.tealamore.nudge.contract.Pick
import com.tealamore.nudge.contract.Task
import com.tealamore.nudge.contract.RestReply
import com.tealamore.nudge.contract.StartReply
import com.tealamore.nudge.contract.TaskList
import com.tealamore.nudge.contract.TimerReply
import com.tealamore.nudge.contract.Update
import com.tealamore.nudge.contract.LoadReply
import com.tealamore.nudge.contract.WorkflowReply
import com.tealamore.nudge.contract.Workflow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * What the real assistant answers, recorded with tools/record_replies.py. The other tests use a
 * stand-in, so this checks that the app reads the real thing and that the stand-in is like it.
 */
class RepliesTest {

    private class Reply(val call: String, val status: Int, val body: JsonElement)

    private val recorded: List<Reply> =
        Json.parseToJsonElement(javaClass.getResource("/assistant_replies.json")!!.readText())
            .jsonObject.getValue("replies").jsonArray.map { it.jsonObject }
            .map { Reply(it.text("call"), it.getValue("status").jsonPrimitive.int, it.getValue("reply")) }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    /** What the app reads each reply as. Null for a call where only the status counts. */
    private val types: Map<String, KSerializer<*>?> = mapOf(
        "GET /v1/current" to Current.serializer(),
        "GET /v1/questions/{id}" to Question.serializer(),
        "GET /v1/questions?status=open" to QuestionList.serializer(),
        "GET /v1/questions?status=recent" to QuestionList.serializer(),
        "POST /v1/questions/{id}/answer" to AnswerReply.serializer(),
        "GET /v1/tasks" to TaskList.serializer(),
        "POST /v1/tasks" to NewTaskReply.serializer(),
        "POST /v1/starts" to StartReply.serializer(),
        "PUT /v1/home" to null,
        "PUT /v1/ride" to null,
        "POST /v1/completions" to CompletionReply.serializer(),
        "DELETE /v1/completions/{id}" to null,
        "PUT /v1/device" to null,
        "GET /v1/activity" to Activity.serializer(),
        "POST /v1/workflows" to WorkflowReply.serializer(),
        "POST /v1/workflows/{id}/ask" to LoadReply.serializer(),
        "POST /v1/timers" to TimerReply.serializer(),
        "DELETE /v1/timers/{id}" to null,
        "POST /v1/free" to FreeReply.serializer(),
        "PUT /v1/rest" to RestReply.serializer(),
        "GET /v1/status" to HouseStatus.serializer(),
        "PUT /v1/settings" to HouseStatus.serializer(),
        "POST /v1/sync" to CopyReply.serializer(),
        "GET /v1/updates/app" to Update.serializer()
    )

    @Test
    fun `every call and every kind of question was recorded`() {
        assertEquals(types.keys, recorded.map { it.call }.toSet())
        assertEquals(emptyList<String>(), Kind.SHOWN - buildList { recorded.forEach { addQuestions(it.body) } }.map { it.text("kind") }.toSet())
    }

    /** The phone's own questions are in BreakRulesTest and GamePlanTest. */
    @Test
    fun `every question can be dismissed`() {
        val questions = buildList { recorded.forEach { addQuestions(it.body) } }
        for (question in questions) {
            val labels = question.getValue("options").jsonArray.map { it.jsonObject.text("label") }
            assertEquals(question.text("text"), 1, labels.count { it == "Dismiss" })
        }
        assertTrue(questions.size > Kind.SHOWN.size)
    }

    @Test
    fun `the app reads every reply, and nothing it reads gets lost`() {
        for (reply in recorded) {
            val type = if (reply.status in 200..299) types.getValue(reply.call) else ErrorReply.serializer()
            if (type != null) assertSame(reply.call, readAndWrite(type, reply.body), reply.body)
        }
        assertEquals("the app waits for something that's never sent", emptySet<String>(), missing - sent)
    }

    /** The questions in a reply. Only a question has options. */
    private fun MutableList<JsonObject>.addQuestions(from: JsonElement) {
        if (from is JsonArray) from.forEach { addQuestions(it) }
        if (from is JsonObject) {
            if ("options" in from) add(from)
            from.values.forEach { addQuestions(it) }
        }
    }

    private val sent = mutableSetOf<String>()
    private val missing = mutableSetOf<String>()

    private fun <T> readAndWrite(type: KSerializer<T>, body: JsonElement): JsonElement =
        ContractJson.encodeToJsonElement(type, ContractJson.decodeFromJsonElement(type, body))

    /** Everything the app knows of must be in the reply, with the same value. The reply may hold more. */
    private fun assertSame(where: String, app: JsonElement, real: JsonElement?) {
        when {
            app is JsonObject && real is JsonObject -> app.forEach { (name, value) ->
                (if (name in real) sent else missing) += "$where $name"
                assertSame("$where $name", value, real[name] ?: JsonNull)
            }
            app is JsonArray && real is JsonArray -> {
                assertEquals("$where: left out", real.size, app.size)
                app.zip(real).forEach { (a, b) -> assertSame(where, a, b) }
            }
            else -> assertEquals(where, real, app)
        }
    }

    // ---- The stand-in ----

    private val http = OkHttpClient()

    private fun FakeAssistant.send(call: String, body: String? = null, path: String = call.substringAfter(' ')): Reply {
        val request = Request.Builder().url(server.url(path)).header("Authorization", "Bearer $key")
            .method(call.substringBefore(' '), body?.toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { response ->
            val text = response.body!!.string()
            Reply(call, response.code, if (text.isEmpty()) JsonNull else Json.parseToJsonElement(text))
        }
    }

    private fun answersOf(fake: FakeAssistant): List<Reply> = with(fake) {
        ask("q1")
        ask("q2")
        tasks = listOf(
            Task("103", "Gym", 60, dueOn = "2026-12-23", firstDueOn = "2026-12-21", pick = Pick("Gym", 60), url = "https://app.asana.com/0/0/103", canStart = true)
        )
        others = listOf(Task("105", "Call mom", dueOn = "2026-12-23", firstDueOn = "2026-12-23", url = "https://app.asana.com/0/0/105"))
        workflows += Workflow("7", "laundry", "Washing", Instant.parse("2026-12-24T01:40:00Z"), canAsk = true)
        val gym = tasks.last()
        val done = """{"id": "c1", "task_gid": "${gym.gid}", "completed_at": "2026-12-24T01:00:00Z"}"""
        val new = { id: String -> """{"id": "$id", "name": "Vacuum", "minutes": 15}""" }
        val answer = """{"answer_id": "a1", "option": "doing", "answered_at": "2026-12-24T01:00:00Z"}"""
        val timer = """{"id": "t1", "minutes": 20, "label": "Water"}"""
        listOf(
            send("GET /v1/current"),
            send("GET /v1/questions/{id}", path = "/v1/questions/q1"),
            send("GET /v1/questions/{id}", path = "/v1/questions/none"),
            send("GET /v1/questions?status=open"),
            send("GET /v1/questions?status=recent"),
            send("POST /v1/questions/{id}/answer", answer, "/v1/questions/q1/answer"),
            send("GET /v1/tasks"),
            send("POST /v1/tasks", new("n1")),
            send("POST /v1/tasks", new("n2").also { asanaDown = true }),
            send("GET /v1/tasks"),
            send("POST /v1/tasks", new("n3").also { asanaRefuses = true }),
            send("PUT /v1/home", """{"at_home": false, "since": "2026-12-24T01:00:00Z"}"""),
            send("PUT /v1/ride", """{"riding": true, "since": "2026-12-24T01:00:00Z"}"""),
            send("POST /v1/starts", """{"id": "s1", "task_gid": "${gym.gid}", "started_at": "2026-12-24T01:00:00Z"}"""),
            send("POST /v1/starts", """{"id": "s2", "task_gid": "404", "started_at": "2026-12-24T01:00:00Z"}"""),
            send("POST /v1/completions", done),
            send("DELETE /v1/completions/{id}", path = "/v1/completions/c1"),
            send("PUT /v1/device", """{"push_token": "token", "app_version": "1.0.7"}"""),
            send("GET /v1/activity"),
            send("POST /v1/workflows", """{"kind": "laundry"}"""),
            send("POST /v1/workflows/{id}/ask", "{}", "/v1/workflows/7/ask"),
            send("POST /v1/workflows/{id}/ask", "{}", "/v1/workflows/8/ask"),
            send("POST /v1/timers", timer),
            send("GET /v1/activity"),
            send("DELETE /v1/timers/{id}", path = "/v1/timers/t1"),
            send("DELETE /v1/timers/{id}", path = "/v1/timers/t1"),
            send("POST /v1/free", "{}"),
            send("PUT /v1/rest", """{"minutes": 60}"""),
            send("GET /v1/status"),
            send("PUT /v1/settings", """{"nudge_engine": "rules"}"""),
            send("POST /v1/sync", "{}"),
            send("GET /v1/updates/app", path = "/v1/updates/app?have=41")
        )
    }

    @Test
    fun `the stand-in answers in the same shape as the real assistant`() {
        val fake = FakeAssistant()
        val answers = try { answersOf(fake) } finally { fake.close() }
        assertEquals("every call is compared", types.keys, answers.map { it.call }.toSet())
        for (answer in answers) {
            val real = recorded.filter { it.call == answer.call && it.status == answer.status }
            assertTrue("${answer.call}: the real assistant never answered ${answer.status}", real.isNotEmpty())
            assertFits(answer.call, answer.body, real.map { it.body })
        }
    }

    /** The fields that the real assistant sends null in, whatever the call: a question looks the same in all of them. */
    private val canBeNull: Set<String> = buildSet { recorded.forEach { addNulls(it.body) } }

    private fun MutableSet<String>.addNulls(from: JsonElement) {
        if (from is JsonArray) from.forEach { addNulls(it) }
        if (from is JsonObject) from.forEach { (name, value) -> if (value is JsonNull) add(name) else addNulls(value) }
    }

    /** The same fields in every object, and each value of a kind that the real one had there too. */
    private fun assertFits(where: String, fake: JsonElement, real: List<JsonElement>) {
        when (fake) {
            is JsonObject -> {
                val objects = real.filterIsInstance<JsonObject>()
                assertTrue("$where is never an object", objects.isNotEmpty())
                // Most replies always have the same fields. The one about updates has fewer when there is none.
                val fits = objects.map { it.keys }.toSet()
                assertTrue("$where: ${fake.keys} instead of one of $fits", fake.keys in fits)
                fake.forEach { (name, value) -> assertFits("$where $name", value, objects.mapNotNull { it[name] }) }
            }
            is JsonArray -> {
                val lists = real.filterIsInstance<JsonArray>()
                assertTrue("$where is never a list", lists.isNotEmpty())
                fake.forEach { assertFits(where, it, lists.flatten()) }
            }
            is JsonNull if where.substringAfterLast(' ') in canBeNull -> Unit
            else -> assertTrue("$where: never ${kindOf(fake)}, but ${real.map(::kindOf).toSet()}", kindOf(fake) in real.map(::kindOf))
        }
    }

    private fun kindOf(value: JsonElement): String = when {
        value is JsonNull -> "null"
        value is JsonPrimitive && value.isString -> "text"
        value is JsonPrimitive && value.booleanOrNull != null -> "true or false"
        value is JsonPrimitive -> "a number"
        else -> "a list or an object"
    }
}
