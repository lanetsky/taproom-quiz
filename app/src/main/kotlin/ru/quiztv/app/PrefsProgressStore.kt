package ru.quiztv.app

import android.content.Context
import ru.quiztv.core.ProgressStore
import java.io.IOException

/**
 * Stores the used-question history across app restarts. commit() is used on
 * purpose: a new game must not start until its questions are marked as used.
 */
class PrefsProgressStore(context: Context) : ProgressStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): String? = prefs.getString(KEY_PROGRESS, null)

    override fun save(data: String) {
        if (!prefs.edit().putString(KEY_PROGRESS, data).commit()) {
            throw IOException("Не удалось сохранить историю вопросов")
        }
    }

    private companion object {
        const val PREFS_NAME = "quiz_progress"
        const val KEY_PROGRESS = "progress_v1"
    }
}
