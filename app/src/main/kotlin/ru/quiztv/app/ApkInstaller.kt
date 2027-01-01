package ru.quiztv.app

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import ru.quiztv.core.UpdateInfo
import java.io.File

/**
 * Installs a downloaded update with the system PackageInstaller. Android always
 * asks the user to confirm the installation; on TV this dialog is driven by the
 * remote. The APK must be signed with the same key as the installed app.
 */
class ApkInstaller(private val activity: Activity) {
    fun canInstall(): Boolean = activity.packageManager.canRequestPackageInstalls()

    fun openPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}")
        )
        activity.startActivity(intent)
    }

    fun validatePackage(file: File, info: UpdateInfo): Boolean {
        val archive = activity.packageManager.getPackageArchiveInfo(file.absolutePath, 0) ?: return false
        if (archive.packageName != activity.packageName) return false
        val versionCode = archive.longVersionCode
        return versionCode == info.versionCode.toLong()
    }

    fun install(file: File) {
        val installer = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(activity.packageName)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0L, file.length()).use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(ACTION_INSTALL_STATUS).setPackage(activity.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pendingIntent = PendingIntent.getBroadcast(activity, sessionId, intent, flags)
            session.commit(pendingIntent.intentSender)
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "ru.quiztv.app.action.INSTALL_STATUS"
    }
}
