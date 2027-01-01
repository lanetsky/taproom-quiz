package ru.quiztv.core

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Local development harness: runs the real game server with the real APK web
 * assets and real question bank, plus a tiny control API used by the browser
 * smoke test. Not shipped in the APK.
 *
 * Control endpoints (http://127.0.0.1:8788):
 *   /start, /continue, /abort, /state, /stop
 */
private object DevProgressStore : ProgressStore {
    private var data: String? = null
    override fun load(): String? = data
    override fun save(data: String) {
        this.data = data
    }
}

private fun envLong(name: String, default: Long): Long = System.getenv(name)?.toLongOrNull() ?: default
private fun envInt(name: String, default: Int): Int = System.getenv(name)?.toIntOrNull() ?: default

fun main() {
    val root = File(System.getProperty("user.dir"))
    val questionsDir = File(root, "app/src/main/assets/questions")
    val webDir = File(root, "app/src/main/assets/web")

    val manifest = File(questionsDir, "manifest.json").readText(Charsets.UTF_8)
    val bank = QuestionBankCodec.loadBank(manifest) { file -> File(questionsDir, file).readText(Charsets.UTF_8) }
    val config = GameConfig(
        rounds = envInt("QUIZ_ROUNDS", 2),
        questionsPerRound = envInt("QUIZ_QPR", 2),
        questionDurationMs = envLong("QUIZ_QUESTION_MS", 15_000),
        revealDurationMs = envLong("QUIZ_REVEAL_MS", 2_500),
        roundIntroDurationMs = envLong("QUIZ_INTRO_MS", 900)
    )
    QuestionBankCodec.validateBank(bank, config)

    val assets = object : AssetProvider {
        override fun read(path: String): ByteArray? {
            if (!path.startsWith("web/")) return null
            val file = File(webDir, path.removePrefix("web/"))
            return if (file.isFile) file.readBytes() else null
        }
    }

    val serverPort = envInt("QUIZ_PORT", 8787)
    val controlPort = envInt("QUIZ_CONTROL_PORT", 8788)
    val server = QuizServer(
        config = config,
        bank = bank,
        progressStore = DevProgressStore,
        assets = assets,
        ports = listOf(serverPort),
        random = Random(2026)
    )
    server.setStateListener { snapshot ->
        println("[state] v${snapshot.version} ${snapshot.phase} round=${snapshot.roundIndex + 1} q=${snapshot.questionIndex + 1} players=${snapshot.players.size}")
    }
    if (!server.start()) {
        System.err.println("Failed to bind server port $serverPort")
        kotlin.system.exitProcess(2)
    }

    val control = HttpServer.create(InetSocketAddress("127.0.0.1", controlPort), 0)
    control.executor = Executors.newSingleThreadExecutor { r -> Thread(r, "dev-control").apply { isDaemon = true } }
    fun respond(exchange: com.sun.net.httpserver.HttpExchange, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    control.createContext("/start") { ex ->
        val query = ex.requestURI.query.orEmpty()
        val theme = query.split('&')
            .firstOrNull { it.startsWith("theme=") }
            ?.removePrefix("theme=")
            ?.takeIf { it.isNotBlank() }
        if (theme != null) {
            server.hostStartGame(GameMode.SingleTheme(theme))
        } else {
            server.hostStartGame(GameMode.Mix)
        }
        respond(ex, "ok")
    }
    control.createContext("/pause") { ex -> server.hostTogglePause(); respond(ex, "ok") }
    control.createContext("/continue") { ex -> server.hostContinue(); respond(ex, "ok") }
    control.createContext("/abort") { ex -> server.abortToLobby(); respond(ex, "ok") }
    control.createContext("/state") { ex -> respond(ex, server.currentState()?.phase?.name ?: "STOPPED") }
    control.createContext("/stop") { ex ->
        respond(ex, "ok")
        Thread {
            Thread.sleep(100)
            server.stop()
            control.stop(0)
            kotlin.system.exitProcess(0)
        }.start()
    }
    control.start()

    println("DEV_SERVER_READY http://127.0.0.1:${server.port}/")
    println("DEV_CONTROL_READY http://127.0.0.1:$controlPort/")
    Thread.currentThread().join()
}
