package ru.quiztv.core

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Assets served to phones. In the Android app they come from the APK's assets;
 * in tests they can be an in-memory map.
 */
interface AssetProvider {
    fun read(path: String): ByteArray?
}

/**
 * Local game server for one TV: serves the player web app over HTTP and keeps
 * phones in sync over WebSocket on the same port.
 */
class QuizServer(
    config: GameConfig,
    bank: QuestionBank,
    progressStore: ProgressStore,
    private val assets: AssetProvider,
    private val ports: List<Int> = (DEFAULT_PORT..DEFAULT_PORT + 9).toList(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    random: Random = Random.Default,
    maxPlayers: Int = MAX_PLAYERS,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    tokenGenerator: () -> String = { UUID.randomUUID().toString() },
    private val heartbeatIntervalMs: Long = 8_000L,
    private val heartbeatTimeoutMs: Long = 60_000L,
    // In the lobby a phone may sit with the screen off for minutes; closing
    // its socket just because WebSocket pongs pause would make "Начать игру"
    // blink and move focus on the TV. Live sockets are therefore kept much
    // longer in the lobby (real tab closes still arrive immediately).
    private val lobbyHeartbeatTimeoutMs: Long = 300_000L,
    hostGraceMs: Long = GameEngine.DEFAULT_GRACE_MS,
    lobbyGraceMs: Long = GameEngine.DEFAULT_LOBBY_GRACE_MS
) {
    init {
        require(heartbeatIntervalMs > 0L) { "heartbeatIntervalMs must be positive" }
        require(heartbeatTimeoutMs > heartbeatIntervalMs) { "heartbeatTimeoutMs must exceed heartbeatIntervalMs" }
        require(lobbyHeartbeatTimeoutMs >= heartbeatTimeoutMs) { "lobbyHeartbeatTimeoutMs must not be less than heartbeatTimeoutMs" }
    }

    private val gson = Gson()
    private val selector = QuestionSelector(bank, progressStore, random)
    private val themes: List<ThemeDto> =
        bank.themes.map { ThemeDto(id = it.id, title = it.title, questionCount = it.questions.size) }
    private val engine = GameEngine(
        config = config,
        maxPlayers = maxPlayers,
        planProvider = { mode -> selector.createGamePlan(config, mode) },
        idGenerator = idGenerator,
        tokenGenerator = tokenGenerator,
        hostGraceMs = hostGraceMs,
        lobbyGraceMs = lobbyGraceMs
    )

    private val engineExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "quiz-engine").apply { isDaemon = true }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "quiz-timer").apply { isDaemon = true }
    }

    /** Active connection per player id. Only touched on the engine thread. */
    private val playerConnections = HashMap<String, ClientSocket>()

    @Volatile
    private var stateListener: ((GameStateSnapshot) -> Unit)? = null

    @Volatile
    private var hostMessageListener: ((String) -> Unit)? = null

    @Volatile
    private var running = false

    @Volatile
    private var closed = false

    private var httpServer: HttpServer? = null

    var port: Int = 0
        private set

    val isRunning: Boolean get() = running

    fun setStateListener(listener: ((GameStateSnapshot) -> Unit)?) {
        stateListener = listener
    }

    fun setOnHostMessageListener(listener: ((String) -> Unit)?) {
        hostMessageListener = listener
    }

    /** Current public state, or null before the server has started. */
    fun currentState(): GameStateSnapshot? {
        if (!running) return null
        return engine.snapshot(clock())
    }

    /**
     * Binds the first free port from [ports]. Returns false when no port could
     * be bound; the server is then stopped and must not be reused.
     */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        if (closed) return false

        var bound: HttpServer? = null
        for (candidatePort in ports) {
            val candidate = HttpServer(candidatePort)
            try {
                // NanoHTTPD applies this socket read timeout to every accepted
            // client socket. Its default 5 s was shorter than the 8 s phone
            // heartbeat, so every idle WebSocket was killed by a read timeout
            // and the phone silently reconnected every few seconds. Use a
            // long timeout (> all heartbeat timeouts): stale connections are
            // closed by our own heartbeat logic instead.
            candidate.start(SOCKET_READ_TIMEOUT_MS, true)
                bound = candidate
                port = candidate.listeningPort
                break
            } catch (_: IOException) {
                try {
                    candidate.stop()
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
                try {
                    candidate.stop()
                } catch (_: Exception) {
                }
            }
        }

        if (bound == null) {
            closed = true
            shutdownExecutors()
            return false
        }

        httpServer = bound
        running = true
        scheduler.scheduleAtFixedRate(
            { onTimerTick() },
            100L,
            100L,
            TimeUnit.MILLISECONDS
        )
        scheduler.scheduleAtFixedRate(
            { onHeartbeatTick() },
            heartbeatIntervalMs,
            heartbeatIntervalMs,
            TimeUnit.MILLISECONDS
        )
        return true
    }

    fun stop() {
        val serverToStop: HttpServer?
        synchronized(this) {
            if (closed) return
            closed = true
            running = false
            serverToStop = httpServer
            httpServer = null
            scheduler.shutdownNow()
        }

        try {
            serverToStop?.stop()
        } catch (_: Exception) {
        }

        post {
            val connections = playerConnections.values.toList()
            playerConnections.clear()
            for (conn in connections) {
                conn.playerId = null
                conn.closeQuietly()
            }
        }
        engineExecutor.shutdown()
        try {
            engineExecutor.awaitTermination(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ------------------------------------------------------------- TV controls

    fun hostStartGame(mode: GameMode = GameMode.Mix) {
        post {
            val before = engine.currentVersion()
            val result = engine.startGame(clock(), mode)
            if (!result.ok) {
                notifyHostMessage(result.message ?: "Не удалось начать игру.")
            }
            if (engine.currentVersion() != before) {
                broadcastState()
            }
        }
    }

    fun hostTogglePause() {
        post {
            val before = engine.currentVersion()
            engine.togglePause(clock())
            if (engine.currentVersion() != before) {
                broadcastState()
            }
        }
    }

    fun hostContinue() {
        post {
            val before = engine.currentVersion()
            engine.hostContinue(clock())
            if (engine.currentVersion() != before) {
                broadcastState()
            }
        }
    }

    fun abortToLobby() {
        post {
            val before = engine.currentVersion()
            engine.abortToLobby(clock())
            if (engine.currentVersion() != before) {
                broadcastState()
            }
        }
    }

    // -------------------------------------------------------------- timer loop

    private fun onTimerTick() {
        if (!running) return
        post {
            if (!running) return@post
            val before = engine.currentVersion()
            val now = clock()
            engine.onTick(now)
            if (engine.currentVersion() != before) {
                broadcastState(now)
            }
        }
    }

    /**
     * WebSocket-level keepalive: browsers answer Ping frames with Pong
     * automatically, even when the tab is in the background. Connections that
     * stay silent for longer than [heartbeatTimeoutMs] are closed and cleaned up.
     */
    private fun onHeartbeatTick() {
        if (!running) return
        post {
            if (!running) return@post
            val now = clock()
            val timeout = if (engine.currentPhase() == Phase.LOBBY) lobbyHeartbeatTimeoutMs else heartbeatTimeoutMs
            for (conn in playerConnections.values.toList()) {
                if (now - conn.lastActivityAt > timeout) {
                    conn.closeQuietly()
                    handleClosed(conn)
                } else {
                    // Application-level keepalive text frame. The WebSocket
                    // protocol Ping from NanoWSD was rejected by Chromium
                    // (abnormal close 1006 every ~8 s, i.e. a quick "reconnect"
                    // right on the heartbeat tick), so a tiny JSON message is
                    // sent instead; the phone ignores unknown message types
                    // but refreshes its liveness timestamp.
                    conn.sendText(KEEPALIVE_JSON)
                }
            }
        }
    }

    // ----------------------------------------------------------- websocket flow

    private fun handleMessage(conn: ClientSocket, raw: String) {
        conn.lastActivityAt = clock()
        val obj: JsonObject = try {
            JsonParser.parseString(raw).asJsonObject
        } catch (_: Exception) {
            return
        }
        val type = obj.stringOrNull("type") ?: return

        if (conn.playerId == null) {
            if (type == "join") {
                handleJoin(conn, obj)
            }
            return
        }

        when (type) {
            "answer" -> handleAnswer(conn, obj)
            "ping" -> conn.sendText(gson.toJson(PongMessage()))
            "start_game" -> handleStartGame(conn, obj)
            "host_continue" -> handleHostContinue(conn)
            "abort_game" -> handleAbortGame(conn)
            "pause" -> handlePause(conn)
            "resume" -> handleResume(conn)
        }
    }

    /** Host phone: finish the current game early and return everyone to the lobby. */
    private fun handleAbortGame(conn: ClientSocket) {
        val playerId = conn.playerId ?: return
        if (!engine.isHost(playerId)) {
            sendNonFatal(conn, "NOT_HOST", "Завершить игру может только ведущий.")
            return
        }
        val before = engine.currentVersion()
        val now = clock()
        val aborted = engine.abortToLobby(now)
        if (!aborted) {
            sendNonFatal(conn, "ABORT_FAILED", "Сейчас нечего завершать.")
        }
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun handleStartGame(conn: ClientSocket, obj: JsonObject) {
        val playerId = conn.playerId ?: return
        if (!engine.isHost(playerId)) {
            sendNonFatal(conn, "NOT_HOST", "Начать игру может только ведущий.")
            return
        }
        val themeId = obj.stringOrNull("themeId")?.takeIf { it.isNotBlank() }
        val mode = if (themeId != null) GameMode.SingleTheme(themeId) else GameMode.Mix
        val before = engine.currentVersion()
        val now = clock()
        val result = engine.startGame(now, mode)
        if (!result.ok) {
            val message = result.message ?: "Не удалось начать игру."
            notifyHostMessage(message)
            sendNonFatal(conn, "START_FAILED", message)
        }
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun handleHostContinue(conn: ClientSocket) {
        val playerId = conn.playerId ?: return
        if (!engine.isHost(playerId)) {
            sendNonFatal(conn, "NOT_HOST", "Продолжить игру может только ведущий.")
            return
        }
        val before = engine.currentVersion()
        val now = clock()
        val continued = engine.hostContinue(now)
        if (!continued) {
            sendNonFatal(conn, "CONTINUE_FAILED", "Сейчас нельзя продолжить игру.")
        }
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun handlePause(conn: ClientSocket) {
        val playerId = conn.playerId ?: return
        val before = engine.currentVersion()
        val now = clock()
        val paused = engine.pauseByPlayer(playerId, now)
        if (!paused) {
            sendNonFatal(conn, "PAUSE_FAILED", "Сейчас нельзя поставить паузу.")
        }
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun handleResume(conn: ClientSocket) {
        val playerId = conn.playerId ?: return
        val before = engine.currentVersion()
        val now = clock()
        val resumed = engine.resumeByPlayer(playerId, now)
        if (!resumed) {
            sendNonFatal(conn, "RESUME_FAILED", "Снять паузу может ведущий или тот, кто её поставил.")
        }
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun sendNonFatal(conn: ClientSocket, code: String, message: String) {
        conn.sendText(gson.toJson(ErrorMessage(code = code, message = message, fatal = false)))
    }

    private fun handleJoin(conn: ClientSocket, obj: JsonObject) {
        if (conn.playerId != null) return
        val name = obj.stringOrNull("name").orEmpty()
        val token = obj.stringOrNull("token")?.takeIf { it.isNotBlank() }
        val now = clock()
        val before = engine.currentVersion()
        val result = engine.join(name, token, now)
        if (!result.ok) {
            if (engine.currentVersion() != before) {
                broadcastState(now)
            }
            conn.sendText(
                gson.toJson(
                    ErrorMessage(
                        code = result.errorCode ?: "JOIN_FAILED",
                        message = result.errorMessage ?: "Не удалось войти в игру.",
                        fatal = true
                    )
                )
            )
            conn.closeQuietly()
            return
        }

        val playerId = result.playerId!!
        conn.playerId = playerId
        conn.lastActivityAt = clock()
        val old = playerConnections.put(playerId, conn)
        if (old != null && old !== conn) {
            old.playerId = null
            old.sendText(
                gson.toJson(
                    ErrorMessage(
                        code = "REPLACED",
                        message = "Игра уже открыта в другой вкладке.",
                        fatal = true
                    )
                )
            )
            old.closeQuietly()
        }

        val snapshot = engine.snapshot(now)
        val you = engine.youFor(playerId)
        conn.sendText(
            gson.toJson(
                WelcomeMessage(
                    playerId = playerId,
                    token = result.token!!,
                    state = snapshot,
                    you = you,
                    themes = themes
                )
            )
        )
        broadcastState(now, skip = conn)
    }

    private fun handleAnswer(conn: ClientSocket, obj: JsonObject) {
        val playerId = conn.playerId ?: return
        val roundIndex = obj.intOrNull("roundIndex") ?: return
        val questionIndex = obj.intOrNull("questionIndex") ?: return
        val optionIndex = obj.intOrNull("optionIndex") ?: return

        val before = engine.currentVersion()
        val now = clock()
        engine.answer(playerId, roundIndex, questionIndex, optionIndex, now)
        if (engine.currentVersion() != before) {
            broadcastState(now)
        }
    }

    private fun handleClosed(conn: ClientSocket) {
        val playerId = conn.playerId ?: return
        if (playerConnections[playerId] !== conn) return
        playerConnections.remove(playerId)
        val before = engine.currentVersion()
        engine.disconnect(playerId, clock())
        if (engine.currentVersion() != before) {
            broadcastState()
        }
    }

    private fun broadcastState(now: Long = clock(), skip: ClientSocket? = null) {
        val snapshot = engine.snapshot(now)
        // Notify the TV listener before phones receive the message, so the TV
        // state is never behind what a client has already seen.
        val listener = stateListener
        if (listener != null) {
            try {
                listener(snapshot)
            } catch (_: Exception) {
            }
        }
        for (conn in playerConnections.values.toList()) {
            if (conn === skip) continue
            val playerId = conn.playerId ?: continue
            val you = engine.youFor(playerId) ?: continue
            conn.sendText(gson.toJson(StateMessage(state = snapshot, you = you, themes = themes)))
        }
    }

    private fun notifyHostMessage(message: String) {
        val listener = hostMessageListener ?: return
        try {
            listener(message)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun post(block: () -> Unit) {
        if (engineExecutor.isShutdown) return
        try {
            engineExecutor.execute {
                try {
                    block()
                } catch (_: Exception) {
                    // Never let a single bad message kill the engine loop.
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun shutdownExecutors() {
        scheduler.shutdownNow()
        engineExecutor.shutdownNow()
    }

    private inner class HttpServer(listenPort: Int) : NanoWSD(listenPort) {
        override fun serveHttp(session: IHTTPSession): Response {
            val uri = session.uri ?: "/"
            if (uri == "/favicon.ico") {
                return newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
            }
            val assetPath: String
            val mime: String
            when (uri) {
                "/", "/index.html" -> {
                    assetPath = "web/index.html"
                    mime = "text/html; charset=utf-8"
                }
                "/style.css" -> {
                    assetPath = "web/style.css"
                    mime = "text/css; charset=utf-8"
                }
                "/app.js" -> {
                    assetPath = "web/app.js"
                    mime = "application/javascript; charset=utf-8"
                }
                "/fonts/inter-cyrillic-ext.woff2",
                "/fonts/inter-cyrillic.woff2",
                "/fonts/inter-latin-ext.woff2",
                "/fonts/inter-latin.woff2" -> {
                    assetPath = "web$uri"
                    mime = "font/woff2"
                }
                else -> return notFound()
            }
            val bytes = assets.read(assetPath) ?: return notFound()
            val response = newFixedLengthResponse(
                Response.Status.OK,
                mime,
                ByteArrayInputStream(bytes),
                bytes.size.toLong()
            )
            response.addHeader("Cache-Control", "no-store")
            response.addHeader("X-Content-Type-Options", "nosniff")
            return response
        }

        private fun notFound(): Response {
            val body = "Страница не найдена".toByteArray(Charsets.UTF_8)
            return newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain; charset=utf-8",
                ByteArrayInputStream(body),
                body.size.toLong()
            )
        }

        override fun openWebSocket(handshake: IHTTPSession): WebSocket {
            return ClientSocket(handshake)
        }
    }

    private inner class ClientSocket(handshake: NanoHTTPD.IHTTPSession) : WebSocket(handshake) {
        @Volatile
        var playerId: String? = null

        @Volatile
        var lastActivityAt: Long = clock()

        @Volatile
        private var sendClosed = false

        private val sendLock = Any()

        override fun onOpen() {
            lastActivityAt = clock()
        }

        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            sendClosed = true
            post { handleClosed(this) }
        }

        override fun onMessage(message: WebSocketFrame) {
            lastActivityAt = clock()
            if (message.opCode != WebSocketFrame.OpCode.Text) return
            val text = try {
                WebSocketFrame.binary2Text(message.binaryPayload)
            } catch (_: Exception) {
                return
            }
            post { handleMessage(this, text) }
        }

        override fun onPong(pong: WebSocketFrame) {
            lastActivityAt = clock()
        }

        override fun onException(exception: IOException) {
            sendClosed = true
            post { handleClosed(this) }
        }

        fun pingHeartbeat() {
            if (sendClosed) return
            try {
                ping(byteArrayOf(0x54, 0x51))
            } catch (_: Exception) {
                sendClosed = true
            }
        }

        fun sendText(text: String): Boolean {
            synchronized(sendLock) {
                if (sendClosed) return false
                return try {
                    send(text)
                    true
                } catch (_: Exception) {
                    sendClosed = true
                    false
                }
            }
        }

        fun closeQuietly() {
            try {
                close(CloseCode.NormalClosure, "bye", false)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------------------------------------------------- wire messages

    private data class WelcomeMessage(
        val type: String = "welcome",
        val playerId: String,
        val token: String,
        val state: GameStateSnapshot,
        val you: YouDto?,
        val themes: List<ThemeDto>
    )

    private data class StateMessage(
        val type: String = "state",
        val state: GameStateSnapshot,
        val you: YouDto,
        val themes: List<ThemeDto>
    )

    private data class PongMessage(
        val type: String = "pong"
    )

    private data class ErrorMessage(
        val type: String = "error",
        val code: String,
        val message: String,
        val fatal: Boolean
    )

    private fun JsonObject.stringOrNull(name: String): String? {
        val element = get(name) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return if (primitive.isString) primitive.asString else null
    }

    private fun JsonObject.intOrNull(name: String): Int? {
        val element = get(name) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isNumber) return null
        return try {
            primitive.asInt
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_PORT = 8787
        private const val KEEPALIVE_JSON = "{\"type\":\"keepalive\"}"
        // Must exceed the longest heartbeat timeout (lobby: 5 min).
        private const val SOCKET_READ_TIMEOUT_MS = 600_000
    }
}
