package ru.quiztv.app

import android.content.Context
import ru.quiztv.core.UpdateInfo
import ru.quiztv.core.UpdateManifestCodec
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Talks to GitHub Releases of the configured public repository:
 *   https://github.com/<repo>/releases/latest/download/latest.json
 *   https://github.com/<repo>/releases/latest/download/taproom-quiz-armeabi-v7a.apk
 *
 * All callbacks are invoked on the update worker thread.
 */
class UpdateManager(
    context: Context,
    private val repo: String,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE
) {
    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "taproom-update").apply { isDaemon = true }
    }

    val manifestUrl: String = "https://github.com/$repo/releases/latest/download/latest.json"

    fun check(callback: (Result<UpdateInfo?>) -> Unit) {
        submit({
            val json = readText(manifestUrl, "application/json")
            val info = UpdateManifestCodec.parse(json)
            if (UpdateManifestCodec.isNewer(info.versionCode, currentVersionCode)) info else null
        }, callback)
    }

    fun download(
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
        callback: (Result<File>) -> Unit
    ) {
        submit({
            downloadApk(info, onProgress)
        }, callback)
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun downloadApk(info: UpdateInfo, onProgress: (Int) -> Unit): File {
        val connection = openFollowingRedirects(info.apkUrl, "application/octet-stream")
        try {
            val cacheDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val temp = File(cacheDir, "update.apk.tmp")
            val target = File(cacheDir, "update.apk")
            val total = connection.contentLengthLong.takeIf { it > 0L } ?: info.size
            if (total > MAX_APK_BYTES) {
                throw IOException("Файл обновления слишком большой")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var lastPercent = Int.MIN_VALUE
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > MAX_APK_BYTES) {
                            throw IOException("Файл обновления слишком большой")
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        val percent = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                    output.flush()
                }
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(info.sha256, ignoreCase = true)) {
                temp.delete()
                throw IOException("Контрольная сумма обновления не совпала")
            }
            if (info.size > 0L && written != info.size) {
                temp.delete()
                throw IOException("Размер загруженного обновления не совпал")
            }
            if (written == 0L) {
                temp.delete()
                throw IOException("Загружен пустой файл обновления")
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            onProgress(100)
            return target
        } finally {
            connection.disconnect()
        }
    }

    private fun readText(url: String, accept: String): String {
        val connection = openFollowingRedirects(url, accept)
        try {
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val sb = StringBuilder()
                val buffer = CharArray(4096)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    sb.append(buffer, 0, read)
                    if (sb.length > 128 * 1024) throw IOException("Слишком большой манифест обновления")
                }
                sb.toString()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openFollowingRedirects(url: String, accept: String): HttpURLConnection {
        var current = URL(url)
        repeat(MAX_REDIRECTS) {
            val connection = current.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "TaproomQuiz/${BuildConfig.VERSION_NAME}")
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                return connection
            }
            if (code in 301..308) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("Перенаправление без адреса (HTTP $code)")
                current = URL(current, location)
            } else {
                connection.disconnect()
                throw IOException("HTTP $code")
            }
        }
        throw IOException("Слишком много перенаправлений")
    }

    private fun <T> submit(task: () -> T, callback: (Result<T>) -> Unit) {
        try {
            executor.execute {
                val result = runCatching { task() }
                try {
                    callback(result)
                } catch (_: Exception) {
                }
            }
        } catch (e: RejectedExecutionException) {
            callback(Result.failure(e))
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 20_000
        const val MAX_REDIRECTS = 8
        const val MAX_APK_BYTES = 80L * 1024L * 1024L
    }
}
