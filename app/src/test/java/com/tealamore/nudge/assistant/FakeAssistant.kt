package com.tealamore.nudge.assistant

import com.tealamore.nudge.contract.Answer
import com.tealamore.nudge.contract.AnswerReply
import com.tealamore.nudge.contract.ContractJson
import com.tealamore.nudge.contract.Current
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.contract.Session
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy

/**
 * A stand-in for the assistant over real HTTP, written from the spec's contract and not from the
 * app's code: keys, errors, questions that close once answered, and one reply per answer id.
 */
class FakeAssistant : AutoCloseable {

    val server = MockWebServer()
    val key = "test-key"

    var session: Session? = null
    val questions = linkedMapOf<String, Question>()
    val answers = mutableListOf<Pair<String, Answer>>()

    /** Cuts the connection for this many requests. */
    @Volatile
    var dropNext = 0

    /** Takes in the next answer but loses the reply, like a phone going through a tunnel. */
    @Volatile
    var loseNextReply = false

    /** Answers everything with this instead. */
    @Volatile
    var broken: (() -> MockResponse)? = null

    private val replies = mutableMapOf<String, String>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeAssistant) { handle(request) }
        }
        server.start()
    }

    fun ask(id: String, kind: String = "nudge", vararg options: String = arrayOf("doing", "snooze", "not_this")) {
        questions[id] = Question(id, kind, text = "Question $id", options = options.map { Option(it, it) })
    }

    private fun handle(request: RecordedRequest): MockResponse {
        if (dropNext > 0) {
            dropNext--
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        broken?.let { return it() }
        if (request.getHeader("Authorization") != "Bearer $key") return error(401, "bad_key")
        val path = request.path!!.trim('/').split('/')
        return when {
            request.path == "/v1/current" -> json(ContractJson.encodeToString(Current.serializer(), Current(session, due())))
            path.size == 3 && path[1] == "questions" && request.method == "GET" ->
                questions[path[2]]?.let { json(ContractJson.encodeToString(Question.serializer(), it)) }
                    ?: error(404, "unknown_question")
            path.size == 4 && path[1] == "questions" && path[3] == "answer" -> answer(path[2], request)
            else -> error(404, "no_such_path")
        }
    }

    private fun answer(id: String, request: RecordedRequest): MockResponse {
        val answer = ContractJson.decodeFromString(Answer.serializer(), request.body.readUtf8())
        val question = questions[id] ?: return error(404, "unknown_question")
        val reply = replies.getOrPut(answer.answerId) {
            val open = question.status == "open"
            if (open) {
                questions[id] = question.copy(status = "answered")
                answers += id to answer
            }
            ContractJson.encodeToString(
                AnswerReply.serializer(), AnswerReply(if (open) "accepted" else "ignored", session, due())
            )
        }
        if (loseNextReply) {
            loseNextReply = false
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return json(reply)
    }

    /** The loudest one, then the newest. */
    private fun due(): Question? = questions.values.reversed().filter { it.status == "open" }
        .maxByOrNull { listOf("silent", "normal", "ring").indexOf(it.alert) }

    fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    fun error(status: Int, code: String) = json("""{"error": {"code": "$code", "message": "No"}}""", status)

    override fun close() = server.shutdown()
}
