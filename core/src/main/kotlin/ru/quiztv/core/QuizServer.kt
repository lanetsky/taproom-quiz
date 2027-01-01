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
    tokenGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    private val gson = Gson()
    private val selector = QuestionSelector(bank, progressStore, random)
    private val engine = GameEngine(
        config = config,
        maxPlayers = maxPlayers,
        planProvider = { mode -> selector.createGamePlan(config, mode) },
        idGenerator = idGenerator,
        tokenGenerator = tokenGenerator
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
                candidate.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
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

    // ----------------------------------------------------------- websocket flow

    private fun handleMessage(conn: ClientSocket, raw: String) {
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
        if (type == "answer") {
            handleAnswer(conn, obj)
        }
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
                    you = you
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
        for (conn in playerConnections.values.toList()) {
            if (conn === skip) continue
            val playerId = conn.playerId ?: continue
            val you = engine.youFor(playerId) ?: continue
            conn.sendText(gson.toJson(StateMessage(state = snapshot, you = you)))
        }
        val listener = stateListener
        if (listener != null) {
            try {
                listener(snapshot)
            } catch (_: Exception) {
            }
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
        private var sendClosed = false

        private val sendLock = Any()

        override fun onOpen() = Unit

        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            sendClosed = true
            post { handleClosed(this) }
        }

        override fun onMessage(message: WebSocketFrame) {
            if (message.opCode != WebSocketFrame.OpCode.Text) return
            val text = try {
                WebSocketFrame.binary2Text(message.binaryPayload)
            } catch (_: Exception) {
                return
            }
            post { handleMessage(this, text) }
        }

        override fun onPong(pong: WebSocketFrame) = Unit

        override fun onException(exception: IOException) {
            sendClosed = true
            post { handleClosed(this) }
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
        val you: YouDto?
    )

    private data class StateMessage(
        val type: String = "state",
        val state: GameStateSnapshot,
        val you: YouDto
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
    }
}
