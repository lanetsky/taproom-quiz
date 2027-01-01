package ru.quiztv.core

import com.google.gson.Gson

/**
 * Update descriptor published as `latest.json` in the GitHub release.
 * The app fetches it from `releases/latest/download/latest.json`.
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long = 0L,
    val notes: String = "",
    val publishedAt: String = ""
)

object UpdateManifestCodec {
    private val gson = Gson()
    private val sha256Regex = Regex("^[0-9a-fA-F]{64}$")

    private data class RawUpdate(
        val versionCode: Int? = null,
        val versionName: String? = null,
        val apkUrl: String? = null,
        val sha256: String? = null,
        val size: Long? = null,
        val notes: String? = null,
        val publishedAt: String? = null
    )

    fun parse(json: String): UpdateInfo {
        val raw = try {
            gson.fromJson(json, RawUpdate::class.java)
        } catch (e: Exception) {
            throw IllegalArgumentException("Некорректный манифест обновления: ${e.message}", e)
        } ?: throw IllegalArgumentException("Пустой манифест обновления")

        val versionCode = raw.versionCode
            ?: throw IllegalArgumentException("В манифесте не указан versionCode")
        require(versionCode > 0) { "versionCode должен быть положительным" }

        val versionName = raw.versionName?.trim().orEmpty()
        require(versionName.isNotEmpty()) { "В манифесте не указан versionName" }

        val apkUrl = raw.apkUrl?.trim().orEmpty()
        require(apkUrl.startsWith("https://")) { "Ссылка на APK должна использовать HTTPS" }

        val sha256 = raw.sha256?.trim().orEmpty()
        require(sha256Regex.matches(sha256)) { "Некорректная контрольная сумма SHA-256" }

        val size = raw.size ?: 0L
        require(size >= 0L) { "Некорректный размер APK" }

        return UpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            apkUrl = apkUrl,
            sha256 = sha256.lowercase(),
            size = size,
            notes = raw.notes?.trim().orEmpty(),
            publishedAt = raw.publishedAt?.trim().orEmpty()
        )
    }

    fun isNewer(remoteVersionCode: Int, currentVersionCode: Int): Boolean =
        remoteVersionCode > currentVersionCode
}
