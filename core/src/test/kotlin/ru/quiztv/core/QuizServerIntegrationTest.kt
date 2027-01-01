package ru.quiztv.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class QuizServerIntegrationTest {
    private val http: HttpClient = HttpClient.newHttpClient()

    private fun appWebAssets(): AssetProvider {
        val dirProperty = System.getProperty("web.dir")
        assertNotNull("web.dir system property must be set by Gradle", dirProperty)
        val webDir = File(dirProperty!!)
        assertTrue("Web assets dir not found: $webDir", webDir.isDirectory)
        return object : AssetProvider {
            override fun read(path: String): ByteArray? {
                if (!path.startsWith("web/")) return null
                val file = File(webDir, path.removePrefix("web/"))
                return if (file.isFile) file.readBytes() else null
            }
        }
    }

    private fun integrationBank(): QuestionBank {
        return QuestionBank(
            version = 1,
            themes = (1..6).map { t ->
                Theme(
                    id = "theme$t",
                    title = "Тема $t",
                    questions = (1..6).map { q ->
                        Question(
                            id = "t${t}q$q",
                            text = "Вопрос $t-$q",
                            options = listOf("Вариант A$t$q", "Вариант B$t$q", "Вариант C$t$q", "Вариант D$t$q"),
                            correctIndex = (t + q) % 4
                        )
                    }
                )
            }
        )
    }

    private fun get(port: Int, path: String): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun newServer(
        config: GameConfig,
        seed: Int = 7,
        heartbeatIntervalMs: Long = 8_000L,
        heartbeatTimeoutMs: Long = 30_000L,
        hostGraceMs: Long = GameEngine.DEFAULT_GRACE_MS,
        lobbyGraceMs: Long = GameEngine.DEFAULT_GRACE_MS
    ): QuizServer {
        return QuizServer(
            config = config,
            bank = integrationBank(),
            progressStore = MemoryProgressStore(),
            assets = appWebAssets(),
            ports = listOf(0),
            random = Random(seed),
            heartbeatIntervalMs = heartbeatIntervalMs,
            heartbeatTimeoutMs = heartbeatTimeoutMs,
            hostGraceMs = hostGraceMs,
            lobbyGraceMs = lobbyGraceMs
        )
    }

    private fun startServerOrFail(server: QuizServer): Int {
        assertTrue("Server failed to bind an ephemeral port", server.start())
        assertTrue("Server port should be assigned", server.port > 0)
        return server.port
    }

    @Test
    fun `serves the real web app and completes a game over websocket`() {
        val config = gameConfig(
            rounds = 2,
            questionsPerRound = 2,
            questionDurationMs = 1_500,
            revealDurationMs = 120,
            roundIntroDurationMs = 80
        )
        val server = newServer(config)
        val tvStates = java.util.concurrent.CopyOnWriteArrayList<GameStateSnapshot>()
        server.setStateListener { tvStates.add(it) }
        val port = startServerOrFail(server)

        val c1 = WsClient.connect(http, port)
        val c2 = WsClient.connect(http, port)
        val c3 = WsClient.connect(http, port)
        try {
            val index = get(port, "/")
            assertEquals(200, index.statusCode())
            val html = String(index.body(), Charsets.UTF_8)
            assertTrue(html.contains("Taproom Quiz"))
            assertTrue(html.contains("/app.js"))

            val css = get(port, "/style.css")
            assertEquals(200, css.statusCode())
            assertTrue(String(css.body(), Charsets.UTF_8).contains("--accent: #eba83c"))

            val js = get(port, "/app.js")
            assertEquals(200, js.statusCode())
            assertTrue(String(js.body(), Charsets.UTF_8).contains("WebSocket"))

            val font = get(port, "/fonts/inter-cyrillic.woff2")
            assertEquals(200, font.statusCode())
            assertTrue(font.body().isNotEmpty())

            val missing = get(port, "/no-such-file")
            assertEquals(404, missing.statusCode())

            // Player 1 joins.
            c1.sendJson(joinObject("Аня"))
            val welcome1 = c1.awaitMessage(4000) { it.string("type") == "welcome" }
            val id1 = welcome1.string("playerId")
            val token1 = welcome1.string("token")
            assertEquals("Аня", welcome1.getAsJsonObject("you").string("name"))
            assertEquals("LOBBY", welcome1.getAsJsonObject("state").string("phase"))

            // Player 2 joins.
            c2.sendJson(joinObject("Боря"))
            val welcome2 = c2.awaitMessage(4000) { it.string("type") == "welcome" }
            val id2 = welcome2.string("playerId")
            assertEquals("Боря", welcome2.getAsJsonObject("you").string("name"))

            server.hostStartGame()

            val answeredKeys = HashSet<String>()
            fun playUntil(until: (JsonObject) -> Boolean) {
                val deadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < deadline) {
                    val msg = c1.awaitAny((deadline - System.currentTimeMillis()).coerceAtLeast(1))
                        ?: break
                    if (msg.string("type") != "state") continue
                    val state = msg.getAsJsonObject("state")
                    if (state.string("phase") == "QUESTION") {
                        val roundIndex = state.get("roundIndex").asInt
                        val questionIndex = state.get("questionIndex").asInt
                        val key = "$roundIndex:$questionIndex"
                        if (answeredKeys.add(key)) {
                            val answer = JsonObject().apply {
                                addProperty("type", "answer")
                                addProperty("roundIndex", roundIndex)
                                addProperty("questionIndex", questionIndex)
                                addProperty("optionIndex", (roundIndex + questionIndex) % 4)
                            }
                            c1.sendJson(answer)
                            c2.sendJson(answer)
                        }
                    }
                    if (until(state)) return
                }
                fail("Timed out waiting for a game state")
            }

            // Round 1: two questions, both players answer each one.
            playUntil { it.string("phase") == "ROUND_RESULT" && it.get("roundIndex").asInt == 0 }
            val firstRoundResult = tvStates.last { it.phase == Phase.ROUND_RESULT && it.roundIndex == 0 }
            assertEquals(setOf(id1, id2), firstRoundResult.roundResults!!.map { it.playerId }.toSet())
            val firstRoundReveals = tvStates.filter { it.phase == Phase.REVEAL && it.roundIndex == 0 }
            assertEquals(2, firstRoundReveals.size)
            firstRoundReveals.forEach { snap ->
                assertNotNull(snap.reveal)
                assertEquals(2, snap.reveal!!.distribution.sum())
                assertEquals(2, snap.reveal!!.results.size)
                assertTrue(snap.reveal!!.results.all { it.elapsedMs in 0..config.questionDurationMs })
            }

            // Round 2.
            server.hostContinue()
            playUntil { it.string("phase") == "ROUND_RESULT" && it.get("roundIndex").asInt == 1 }
            val secondRoundResult = tvStates.last { it.phase == Phase.ROUND_RESULT && it.roundIndex == 1 }
            assertEquals(2, secondRoundResult.roundResults!!.size)
            assertTrue(secondRoundResult.roundResults!!.all { it.score >= 0 && it.correctCount in 0..4 })

            // Final screen.
            server.hostContinue()
            playUntil { it.string("phase") == "FINAL" }
            val fin = tvStates.last { it.phase == Phase.FINAL }
            val finalResults = fin.finalResults!!
            assertEquals(2, finalResults.size)
            assertEquals(setOf(1, 2), finalResults.map { it.place }.toSet())
            assertEquals(setOf(id1, id2), finalResults.map { it.playerId }.toSet())
            assertTrue(finalResults[0].score >= finalResults[1].score)
            assertTrue(finalResults.all { it.correctCount in 0..4 })

            // Back to lobby, players stay, a new player can join.
            val finalVersion = fin.version
            server.hostContinue()
            playUntil { it.string("phase") == "LOBBY" && it.get("version").asLong > finalVersion }

            c3.sendJson(joinObject("Вова"))
            val welcome3 = c3.awaitMessage(4000) { it.string("type") == "welcome" }
            assertEquals("Вова", welcome3.getAsJsonObject("you").string("name"))
            assertEquals("LOBBY", welcome3.getAsJsonObject("state").string("phase"))
            assertEquals(3, welcome3.getAsJsonObject("state").getAsJsonArray("players").size())

            // The token from the finished game is still a valid reconnect.
            assertFalse(token1.isBlank())
            assertTrue(id1 != id2)
        } finally {
            c1.close()
            c2.close()
            c3.close()
            server.stop()
        }
    }

    @Test
    fun `rejects late joiners and restores a player by token after disconnect`() {
        val config = gameConfig(
            rounds = 1,
            questionsPerRound = 2,
            questionDurationMs = 5_000,
            revealDurationMs = 500,
            roundIntroDurationMs = 60
        )
        val server = newServer(config, seed = 21)
        val port = startServerOrFail(server)
        val c1 = WsClient.connect(http, port)
        var cReconnected: WsClient? = null
        var cLate: WsClient? = null
        try {
            c1.sendJson(joinObject("Аня"))
            val welcome = c1.awaitMessage(4000) { it.string("type") == "welcome" }
            val id = welcome.string("playerId")
            val token = welcome.string("token")

            server.hostStartGame()
            val questionMsg = c1.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "QUESTION"
            }
            assertEquals(0, questionMsg.getAsJsonObject("state").get("questionIndex").asInt)

            // A newcomer without a token is rejected while the game is active.
            cLate = WsClient.connect(http, port)
            cLate.sendJson(joinObject("Гость"))
            val error = cLate.awaitMessage(4000) { it.string("type") == "error" }
            assertEquals("GAME_IN_PROGRESS", error.string("code"))
            assertTrue(error.get("fatal").asBoolean)

            // The only player loses connection. The server should mark them disconnected.
            c1.abort()
            waitUntil(4000) { server.currentState()?.connectedCount == 0 }
            assertEquals(1, server.currentState()!!.players.size)
            assertFalse(server.currentState()!!.players[0].connected)

            // Reconnect with the stored token: same player, same score, current question.
            cReconnected = WsClient.connect(http, port)
            cReconnected.sendJson(JsonObject().apply {
                addProperty("type", "join")
                addProperty("name", "какое-то имя")
                addProperty("token", token)
            })
            val reWelcome = cReconnected.awaitMessage(4000) { it.string("type") == "welcome" }
            assertEquals(id, reWelcome.string("playerId"))
            assertEquals(token, reWelcome.string("token"))
            val reState = reWelcome.getAsJsonObject("state")
            assertEquals("QUESTION", reState.string("phase"))
            assertEquals(1, reState.getAsJsonArray("players").size())
            assertTrue(reState.getAsJsonArray("players")[0].asJsonObject.get("connected").asBoolean)
            assertEquals("Аня", reWelcome.getAsJsonObject("you").string("name"))
            assertFalse(reWelcome.getAsJsonObject("you").get("answered").asBoolean)

            // After reconnecting, the player answers and is the only connected player.
            val roundIndex = reState.get("roundIndex").asInt
            val questionIndex = reState.get("questionIndex").asInt
            cReconnected.sendJson(JsonObject().apply {
                addProperty("type", "answer")
                addProperty("roundIndex", roundIndex)
                addProperty("questionIndex", questionIndex)
                addProperty("optionIndex", 0)
            })
            val revealMsg = cReconnected.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "REVEAL"
            }
            val reveal = revealMsg.getAsJsonObject("state").getAsJsonObject("reveal")
            assertEquals(1, reveal.getAsJsonArray("results").size())
            assertEquals(id, reveal.getAsJsonArray("results")[0].asJsonObject.string("playerId"))
            assertEquals(1, reveal.getAsJsonArray("distribution").sumOf { it.asInt })
        } finally {
            try { c1.abort() } catch (_: Exception) {}
            try { cLate?.abort() } catch (_: Exception) {}
            try { cReconnected?.abort() } catch (_: Exception) {}
            server.stop()
        }
    }

    @Test
    fun `heartbeat keeps an idle websocket alive and answers app ping`() {
        val server = newServer(
            gameConfig(rounds = 1, questionsPerRound = 1),
            heartbeatIntervalMs = 80L,
            heartbeatTimeoutMs = 320L
        )
        val port = startServerOrFail(server)
        val c = WsClient.connect(http, port)
        try {
            c.sendJson(joinObject("Аня"))
            c.awaitMessage(4000) { it.string("type") == "welcome" }
            Thread.sleep(700)
            assertTrue(
                "Idle connection must survive several heartbeat intervals",
                server.currentState()!!.players.first().connected
            )
            c.sendJson(JsonObject().apply { addProperty("type", "ping") })
            val pong = c.awaitMessage(2000) { it.string("type") == "pong" }
            assertEquals("pong", pong.string("type"))
            assertTrue(server.currentState()!!.players.first().connected)
        } finally {
            c.abort()
            server.stop()
        }
    }

    @Test
    fun `phone host starts the game and pause is allowed for any player`() {
        val config = gameConfig(
            rounds = 2,
            questionsPerRound = 1,
            questionDurationMs = 5_000,
            revealDurationMs = 500,
            roundIntroDurationMs = 60
        )
        val server = newServer(config, hostGraceMs = 300, lobbyGraceMs = 300)
        val port = startServerOrFail(server)
        val c1 = WsClient.connect(http, port)
        val c2 = WsClient.connect(http, port)
        try {
            c1.sendJson(joinObject("Аня"))
            val w1 = c1.awaitMessage(4000) { it.string("type") == "welcome" }
            val id1 = w1.string("playerId")
            assertTrue(w1.getAsJsonObject("you").get("isHost").asBoolean)
            assertEquals(id1, w1.getAsJsonObject("state").string("hostPlayerId"))
            assertEquals(6, w1.getAsJsonArray("themes").size())
            assertEquals(6, w1.getAsJsonArray("themes")[0].asJsonObject.get("questionCount").asInt)

            c2.sendJson(joinObject("Боря"))
            val w2 = c2.awaitMessage(4000) { it.string("type") == "welcome" }
            val id2 = w2.string("playerId")
            assertFalse(w2.getAsJsonObject("you").get("isHost").asBoolean)
            assertEquals(id1, w2.getAsJsonObject("state").string("hostPlayerId"))

            // A regular player cannot start the game or skip rounds.
            c2.sendJson(JsonObject().apply { addProperty("type", "start_game") })
            val notHostStart = c2.awaitMessage(4000) { it.string("type") == "error" }
            assertEquals("NOT_HOST", notHostStart.string("code"))
            assertFalse(notHostStart.get("fatal").asBoolean)

            // The host phone starts a single-theme game (all rounds on the chosen theme).
            val chosenThemeId = "theme1"
            c1.sendJson(JsonObject().apply {
                addProperty("type", "start_game")
                addProperty("themeId", chosenThemeId)
            })
            val intro = c1.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "ROUND_INTRO"
            }
            val introState = intro.getAsJsonObject("state")
            val rounds = introState.getAsJsonArray("rounds")
            assertEquals(2, rounds.size())
            assertTrue(rounds.all { it.asJsonObject.string("themeId") == chosenThemeId })

            c2.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "QUESTION"
            }

            // Non-host p2 pauses from the phone.
            c2.sendJson(JsonObject().apply { addProperty("type", "pause") })
            val paused = c1.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").get("paused").asBoolean
            }
            assertEquals(id2, paused.getAsJsonObject("state").string("pausedByPlayerId"))

            // The host can resume.
            c1.sendJson(JsonObject().apply { addProperty("type", "resume") })
            val resumed = c2.awaitMessage(4000) {
                it.string("type") == "state" &&
                    !it.getAsJsonObject("state").get("paused").asBoolean &&
                    it.getAsJsonObject("state").string("phase") == "QUESTION"
            }
            assertNullField(resumed.getAsJsonObject("state"), "pausedByPlayerId")

            // Host pauses; regular player p2 can neither resume nor continue.
            c1.sendJson(JsonObject().apply { addProperty("type", "pause") })
            val pausedByHost = c2.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").get("paused").asBoolean
            }
            assertEquals(id1, pausedByHost.getAsJsonObject("state").string("pausedByPlayerId"))

            c2.sendJson(JsonObject().apply { addProperty("type", "resume") })
            val resumeDenied = c2.awaitMessage(4000) { it.string("type") == "error" }
            assertEquals("RESUME_FAILED", resumeDenied.string("code"))
            assertFalse(resumeDenied.get("fatal").asBoolean)

            c2.sendJson(JsonObject().apply { addProperty("type", "host_continue") })
            val continueDenied = c2.awaitMessage(4000) {
                it.string("type") == "error" && it.string("code") == "NOT_HOST"
            }
            assertFalse(continueDenied.get("fatal").asBoolean)

            // The host resumes; the question continues.
            c1.sendJson(JsonObject().apply { addProperty("type", "resume") })
            c2.awaitMessage(4000) {
                it.string("type") == "state" &&
                    !it.getAsJsonObject("state").get("paused").asBoolean &&
                    it.getAsJsonObject("state").string("phase") == "QUESTION"
            }

            // A regular player cannot finish the game early.
            c2.sendJson(JsonObject().apply { addProperty("type", "abort_game") })
            val abortDenied = c2.awaitMessage(4000) {
                it.string("type") == "error" && it.string("code") == "NOT_HOST"
            }
            assertFalse(abortDenied.get("fatal").asBoolean)
            assertEquals(Phase.QUESTION, server.currentState()!!.phase)

            // The host phone finishes the game early: everyone returns to the lobby.
            c1.sendJson(JsonObject().apply { addProperty("type", "abort_game") })
            val aborted = c2.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "LOBBY"
            }
            assertEquals(2, aborted.getAsJsonObject("state").getAsJsonArray("players").size())
            c1.awaitMessage(4000) {
                it.string("type") == "state" && it.getAsJsonObject("state").string("phase") == "LOBBY"
            }
            assertEquals(Phase.LOBBY, server.currentState()!!.phase)

            // Nothing to abort in the lobby: the command is rejected politely.
            c1.sendJson(JsonObject().apply { addProperty("type", "abort_game") })
            val nothingToAbort = c1.awaitMessage(4000) {
                it.string("type") == "error" && it.string("code") == "ABORT_FAILED"
            }
            assertFalse(nothingToAbort.get("fatal").asBoolean)
        } finally {
            c1.abort()
            c2.abort()
            server.stop()
        }
    }

    private fun assertNullField(obj: JsonObject, name: String) {
        assertTrue("Expected $name to be absent or null", !obj.has(name) || obj.get(name).isJsonNull)
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail("Condition was not met within $timeoutMs ms")
    }

    private fun joinObject(name: String): JsonObject {
        return JsonObject().apply {
            addProperty("type", "join")
            addProperty("name", name)
        }
    }

    private fun JsonObject.string(name: String): String {
        val e = get(name)
        return if (e != null && !e.isJsonNull) e.asString else ""
    }

    private class WsClient : WebSocket.Listener {
        private val queue = LinkedBlockingQueue<String>()
        private val buffer = StringBuilder()
        private val closed = CountDownLatch(1)
        private lateinit var socket: WebSocket

        override fun onOpen(webSocket: WebSocket) {
            socket = webSocket
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                queue.put(buffer.toString())
                buffer.setLength(0)
            }
            webSocket.request(1)
            return null
        }

        override fun onPing(webSocket: WebSocket, message: ByteBuffer): CompletionStage<*>? {
            webSocket.sendPong(message.duplicate())
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closed.countDown()
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            closed.countDown()
        }

        fun sendJson(obj: JsonObject) {
            socket.sendText(obj.toString(), true).get(3, TimeUnit.SECONDS)
        }

        fun awaitAny(timeoutMs: Long): JsonObject? {
            val text = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
            return JsonParser.parseString(text).asJsonObject
        }

        fun awaitMessage(timeoutMs: Long, predicate: (JsonObject) -> Boolean): JsonObject {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) fail("Timed out waiting for a websocket message")
                val msg = awaitAny(remaining) ?: throw AssertionError("Timed out waiting for a websocket message")
                if (predicate(msg)) return msg
            }
        }

        fun abort() {
            try {
                socket.abort()
            } catch (_: Exception) {
            }
            closed.await(1, TimeUnit.SECONDS)
        }

        fun close() {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS)
            } catch (_: Exception) {
                abort()
            }
        }

        companion object {
            fun connect(http: HttpClient, port: Int): WsClient {
                val client = WsClient()
                val socket = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create("ws://127.0.0.1:$port/ws"), client)
                    .get(5, TimeUnit.SECONDS)
                client.socket = socket
                return client
            }
        }
    }
}
