package ru.quiztv.app

import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import ru.quiztv.core.GameConfig
import ru.quiztv.core.GameMode
import ru.quiztv.core.GameStateSnapshot
import ru.quiztv.core.Phase
import ru.quiztv.core.QuestionBank
import ru.quiztv.core.QuestionBankCodec
import ru.quiztv.core.QuizServer
import ru.quiztv.core.UpdateInfo
import java.io.File

class MainActivity : Activity() {

    private lateinit var renderer: TvRenderer
    private lateinit var updateManager: UpdateManager
    private val installer: ApkInstaller by lazy { ApkInstaller(this) }
    private val handler = Handler(Looper.getMainLooper())

    // TV-only sound effects. The policy is pure Kotlin; QuizSounds wraps SoundPool.
    private val soundPolicy = SoundPolicy()
    private var sounds: QuizSounds? = null
    private var soundsEnabled = true
    private var foreground = true

    private var server: QuizServer? = null
    private var currentState: GameStateSnapshot? = null
    private var joinUrl: String? = null
    private var serverStarting = false
    private var destroyed = false

    // Mode selection is a TV-only screen shown while the server is still in LOBBY.
    private var modeSelectOpen = false
    private var modeStartPending = false

    // Self-update state.
    private var updateLabel: String? = null
    private var availableUpdate: UpdateInfo? = null
    private var checkingUpdates = false
    private var downloadInProgress = false
    private var updateDialogVisible = false
    private var pendingUpdateAfterPermission: UpdateInfo? = null
    private var awaitingInstallPermission = false
    private var installReceiverRegistered = false
    private var wifiLock: WifiManager.WifiLock? = null

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE
            )
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) {
                        try {
                            startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (e: Exception) {
                            Log.e(TAG, "Cannot launch system installer", e)
                            showUpdateError("Не удалось открыть системный установщик обновлений.")
                        }
                    }
                }

                PackageInstaller.STATUS_SUCCESS -> {
                    Toast.makeText(applicationContext, "Обновление установлено", Toast.LENGTH_LONG).show()
                }

                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    Toast.makeText(applicationContext, "Установка обновления отменена", Toast.LENGTH_LONG).show()
                }

                else -> {
                    val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    showUpdateError(
                        "Не удалось установить обновление" +
                            if (!detail.isNullOrBlank()) ": $detail" else "."
                    )
                }
            }
        }
    }

    private val countdownTicker = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                val remaining = renderer.updateCountdown()
                val state = currentState
                if (remaining >= 0L && state != null &&
                    state.phase == Phase.QUESTION && !state.paused
                ) {
                    playCues(soundPolicy.onCountdown(remaining))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "countdown tick failed", t)
            }
            handler.postDelayed(this, 100L)
        }
    }

    private val networkTicker = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                val state = currentState
                if (state != null && state.phase == Phase.LOBBY && server != null && !modeSelectOpen) {
                    val changed = refreshJoinUrl()
                    if (changed) {
                        renderer.render(state, joinUrl, updateLabel, soundsEnabled)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "network tick failed", t)
            }
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(Palette.BG))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        updateManager = UpdateManager(applicationContext, BuildConfig.UPDATE_REPO)
        registerInstallReceiver()
        val soundPrefs = getSharedPreferences(SOUND_PREFS, MODE_PRIVATE)
        soundsEnabled = soundPrefs.getBoolean(KEY_SOUND_ENABLED, true)
        sounds = try {
            QuizSounds(applicationContext)
        } catch (t: Throwable) {
            Log.w(TAG, "Sounds are not available", t)
            null
        }

        renderer = TvRenderer(this, object : TvRenderer.Callbacks {
            override fun onStartGame() {
                try {
                    val state = currentState
                    if (state != null && state.phase == Phase.LOBBY && server != null) {
                        if (state.players.none { it.connected }) {
                            Toast.makeText(
                                applicationContext,
                                "Ожидаем первого игрока — подключитесь по QR-коду.",
                                Toast.LENGTH_SHORT
                            ).show()
                            return
                        }
                        modeSelectOpen = true
                        modeStartPending = false
                        renderer.showModeSelect()
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "onStartGame failed", t)
                    modeSelectOpen = false
                }
            }

            override fun onSelectMode(mode: GameMode) {
                try {
                    if (!modeSelectOpen || modeStartPending) return
                    val srv = server ?: return
                    modeStartPending = true
                    srv.hostStartGame(mode)
                } catch (t: Throwable) {
                    Log.e(TAG, "onSelectMode failed", t)
                    modeStartPending = false
                }
            }

            override fun onContinue() {
                server?.hostContinue()
            }

            override fun onRetry() {
                restartServer()
            }

            override fun onTogglePause() {
                server?.hostTogglePause()
            }

            override fun onCheckUpdates() {
                checkUpdates(manual = true)
            }

            override fun onToggleSound() {
                toggleSound()
            }
        })
        setContentView(renderer.rootView)
        renderer.showStatus("Taproom Quiz", "Запуск игры…")
        startServerAsync()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        resumeInstallAfterPermissionIfNeeded()
        applyBackgroundMusic(currentState)
    }

    override fun onPause() {
        // No ticks or fanfares while the app is hidden (system dialogs, settings…).
        foreground = false
        try {
            sounds?.stopAll()
        } catch (_: Throwable) {
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        releaseWifiLock()
        if (installReceiverRegistered) {
            try {
                unregisterReceiver(installReceiver)
            } catch (_: Exception) {
            }
            installReceiverRegistered = false
        }
        if (::updateManager.isInitialized) {
            updateManager.shutdown()
        }
        try {
            sounds?.release()
        } catch (_: Throwable) {
        }
        sounds = null
        val srv = server
        server = null
        currentState = null
        srv?.setStateListener(null)
        srv?.setOnHostMessageListener(null)
        if (srv != null) {
            Thread({ srv.stop() }, "quiz-stop").start()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Back closes the per-player answer breakdown first, returning to the results.
        if (renderer.closePlayerDetails()) {
            return
        }
        if (modeSelectOpen) {
            modeSelectOpen = false
            modeStartPending = false
            val state = currentState
            if (state != null && state.phase == Phase.LOBBY) {
                refreshJoinUrl()
                renderer.render(state, joinUrl, updateLabel, soundsEnabled)
            }
            return
        }
        val state = currentState
        if (state == null || server == null || state.phase == Phase.LOBBY) {
            exitCompletely()
            return
        }
        showAbortDialog()
    }

    /**
     * "Back" in the lobby closes the app for real: stops the quiz server,
     * removes the task from recents and terminates the process, so nothing
     * stays hanging in the background.
     */
    private fun exitCompletely() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        releaseWifiLock()
        try {
            sounds?.release()
        } catch (_: Throwable) {
        }
        sounds = null
        val srv = server
        server = null
        currentState = null
        srv?.setStateListener(null)
        srv?.setOnHostMessageListener(null)
        if (srv != null) {
            Thread({ srv.stop() }, "quiz-stop").start()
        }
        finishAndRemoveTask()
        // Give the system a moment to process finishAndRemoveTask, then make
        // sure the process is gone as well (no cached background process).
        Handler(Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 250L)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!modeSelectOpen && event?.repeatCount == 0) {
            val state = currentState
            val canPause = state != null && (
                state.phase == Phase.ROUND_INTRO ||
                    state.phase == Phase.QUESTION ||
                    state.phase == Phase.REVEAL
                )
            if (canPause) {
                when (keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_MEDIA_PAUSE,
                    KeyEvent.KEYCODE_HEADSETHOOK -> {
                        server?.hostTogglePause()
                        return true
                    }

                    KeyEvent.KEYCODE_MEDIA_PLAY -> if (state?.paused == true) {
                        server?.hostTogglePause()
                        return true
                    }
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    // ------------------------------------------------------------- game server

    private fun startServerAsync() {
        if (serverStarting || destroyed) return
        serverStarting = true
        renderer.showStatus("Taproom Quiz", "Запуск игры…")

        Thread({
            var created: QuizServer? = null
            var failure: String? = null
            var loadedThemes: List<ThemeOption> = emptyList()
            try {
                val bank = loadBankFromAssets()
                QuestionBankCodec.validateBank(bank, GAME_CONFIG)
                loadedThemes = bank.themes.map { ThemeOption(it.id, it.title, it.questions.size) }
                val srv = QuizServer(
                    config = GAME_CONFIG,
                    bank = bank,
                    progressStore = PrefsProgressStore(applicationContext),
                    assets = AndroidAssetProvider(assets)
                )
                created = srv
                if (!srv.start()) {
                    throw IllegalStateException(
                        "Не удалось открыть сетевой порт. Проверьте сеть и попробуйте ещё раз."
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Server start failed", t)
                failure = t.message?.takeIf { it.isNotBlank() } ?: "Неизвестная ошибка"
                try {
                    created?.stop()
                } catch (_: Exception) {
                }
                created = null
            }

            runOnUiThread {
                serverStarting = false
                if (destroyed) {
                    created?.let { srv ->
                        Thread({ srv.stop() }, "quiz-stop").start()
                    }
                    return@runOnUiThread
                }
                renderer.setThemes(loadedThemes)
                val srv = created
                if (srv == null) {
                    renderer.showStatus(
                        "Не удалось запустить игру",
                        failure ?: "Неизвестная ошибка",
                        "Повторить"
                    ) { restartServer() }
                    return@runOnUiThread
                }

                server = srv
                joinUrl = null
                modeSelectOpen = false
                modeStartPending = false
                srv.setOnHostMessageListener { message ->
                    runOnUiThread {
                        if (!destroyed && !isFinishing) {
                            if (modeSelectOpen) modeStartPending = false
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                srv.setStateListener { snapshot ->
                    runOnUiThread {
                        if (!destroyed && !isFinishing) {
                            currentState = snapshot
                            onStateChanged()
                        }
                    }
                }
                currentState = srv.currentState()
                acquireWifiLock()
                onStateChanged()
                handler.removeCallbacks(countdownTicker)
                handler.removeCallbacks(networkTicker)
                handler.post(countdownTicker)
                handler.post(networkTicker)
                checkUpdates(manual = false)
            }
        }, "quiz-start").start()
    }

    /**
     * Keeps the TV Wi-Fi radio in a low-latency state while the quiz server is
     * running so phones do not lose their WebSocket connection during sleep.
     */
    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            if (wifiLock?.isHeld == true) return
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(mode, "TaproomQuiz:lan").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wi-Fi lock is not available", e)
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun restartServer() {
        if (serverStarting) return
        val old = server
        server = null
        currentState = null
        joinUrl = null
        modeSelectOpen = false
        modeStartPending = false
        handler.removeCallbacks(countdownTicker)
        handler.removeCallbacks(networkTicker)
        if (old != null) {
            old.setStateListener(null)
            old.setOnHostMessageListener(null)
            Thread({ old.stop() }, "quiz-stop").start()
        }
        startServerAsync()
    }

    private fun onStateChanged() {
        val state = currentState ?: return
        try {
            if (modeSelectOpen) {
                if (state.phase == Phase.LOBBY) {
                    // The host is choosing a mode; lobby updates stay behind that screen.
                    return
                }
                modeSelectOpen = false
                modeStartPending = false
            }
            if (state.phase == Phase.LOBBY) {
                refreshJoinUrl()
            }
            renderer.render(
                state,
                if (state.phase == Phase.LOBBY) joinUrl else null,
                updateLabel,
                soundsEnabled
            )
        } catch (t: Throwable) {
            Log.e(TAG, "onStateChanged failed", t)
        }
        playCues(soundPolicy.onState(state))
        applyBackgroundMusic(state)
    }

    private fun toggleSound() {
        soundsEnabled = !soundsEnabled
        try {
            getSharedPreferences(SOUND_PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_SOUND_ENABLED, soundsEnabled)
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot save sound preference", t)
        }
        if (!soundsEnabled) {
            try {
                sounds?.stopAll()
            } catch (_: Throwable) {
            }
        }
        val state = currentState
        if (state != null && state.phase == Phase.LOBBY && !modeSelectOpen) {
            renderer.render(state, joinUrl, updateLabel, soundsEnabled)
        }
        applyBackgroundMusic(state)
    }

    /**
     * Background music follows the phase: loops during an active question,
     * fades out and pauses on the pause screen (resumes in place), and fades
     * out and rewinds on reveal, results, intro and lobby.
     */
    private fun applyBackgroundMusic(state: GameStateSnapshot?) {
        val player = sounds ?: return
        if (!soundsEnabled || !foreground) return
        when (soundPolicy.backgroundAction(state)) {
            BackgroundMusicAction.START -> player.startBackground()
            BackgroundMusicAction.PAUSE -> player.pauseBackground()
            BackgroundMusicAction.STOP -> player.stopBackground()
        }
    }

    private fun playCues(cues: List<SoundCue>) {
        if (cues.isEmpty() || !soundsEnabled || !foreground) return
        val player = sounds ?: return
        for (cue in cues) {
            try {
                player.play(cue)
            } catch (t: Throwable) {
                Log.w(TAG, "Sound playback failed", t)
            }
        }
    }

    private fun refreshJoinUrl(): Boolean {
        val srv = server ?: return false
        val ip = NetworkUtils.findLanIpv4()
        val newUrl = ip?.let { "http://$it:${srv.port}/" }
        val changed = newUrl != joinUrl
        joinUrl = newUrl
        return changed
    }

    private fun loadBankFromAssets(): QuestionBank {
        val manifest = assets.open("questions/manifest.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        return QuestionBankCodec.loadBank(manifest) { file ->
            assets.open("questions/$file")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }
    }

    // ----------------------------------------------------------- self-update

    private fun registerInstallReceiver() {
        if (installReceiverRegistered) return
        val filter = IntentFilter(ApkInstaller.ACTION_INSTALL_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(installReceiver, filter)
        }
        installReceiverRegistered = true
    }

    private fun resumeInstallAfterPermissionIfNeeded() {
        if (!awaitingInstallPermission) return
        val info = pendingUpdateAfterPermission
        if (installer.canInstall()) {
            awaitingInstallPermission = false
            pendingUpdateAfterPermission = null
            if (info != null) startUpdateDownload(info)
        } else {
            awaitingInstallPermission = false
        }
    }

    private fun checkUpdates(manual: Boolean) {
        if (destroyed || isFinishing) return
        if (checkingUpdates) {
            if (manual) Toast.makeText(this, "Проверяем обновления…", Toast.LENGTH_SHORT).show()
            return
        }
        checkingUpdates = true
        if (manual) Toast.makeText(this, "Проверяем обновления…", Toast.LENGTH_SHORT).show()

        updateManager.check { result ->
            runOnUiThread {
                checkingUpdates = false
                if (destroyed || isFinishing) return@runOnUiThread
                result.fold(
                    onSuccess = { info ->
                        if (info != null) {
                            availableUpdate = info
                            applyUpdateLabel()
                            // The automatic check only updates the "Обновить до X"
                            // button label in the lobby. The dialog is shown only
                            // after an explicit press, so a background check can
                            // never pop up and be confirmed by accident (which
                            // would restart the app and drop the running game).
                            if (manual) {
                                if (canShowUpdateUi()) {
                                    showUpdateAvailableDialog(info)
                                } else {
                                    showInfoDialog(
                                        "Доступно обновление",
                                        "Версия ${info.versionName} уже доступна. Откройте лобби, чтобы установить её."
                                    )
                                }
                            }
                        } else {
                            availableUpdate = null
                            applyUpdateLabel()
                            if (manual) {
                                showInfoDialog(
                                    "Обновления",
                                    "Установлена последняя версия Taproom Quiz (${BuildConfig.VERSION_NAME})."
                                )
                            }
                        }
                    },
                    onFailure = { error ->
                        if (manual) {
                            showUpdateError(
                                "Не удалось проверить обновления: ${error.message ?: "нет связи с GitHub"}"
                            )
                        }
                    }
                )
            }
        }
    }

    private fun applyUpdateLabel() {
        val label = availableUpdate?.let { "Обновить до ${it.versionName}" }
        if (label == updateLabel) return
        updateLabel = label
        val state = currentState
        if (state != null && state.phase == Phase.LOBBY && !modeSelectOpen) {
            renderer.render(state, joinUrl, updateLabel, soundsEnabled)
        }
    }

    private fun canShowUpdateUi(): Boolean {
        val state = currentState
        return !destroyed && !isFinishing && !modeSelectOpen && !updateDialogVisible &&
            !downloadInProgress && state != null && state.phase == Phase.LOBBY
    }

    private fun showUpdateAvailableDialog(info: UpdateInfo) {
        if (updateDialogVisible || destroyed || isFinishing) return
        updateDialogVisible = true
        val message = buildString {
            append("Доступна версия ").append(info.versionName)
            append(" (установлена ").append(BuildConfig.VERSION_NAME).append(").")
            if (info.notes.isNotBlank()) {
                append("\n\n")
                append(info.notes.take(700))
            }
        }
        showTvDialog(
            title = "Доступно обновление",
            message = message,
            positiveText = "Обновить",
            onPositive = {
                updateDialogVisible = false
                availableUpdate?.let { startUpdateFlow(it) }
            },
            negativeText = "Позже",
            onNegative = { updateDialogVisible = false },
            onCancel = { updateDialogVisible = false }
        )
    }

    private fun startUpdateFlow(info: UpdateInfo) {
        if (downloadInProgress || destroyed || isFinishing) return
        if (!installer.canInstall()) {
            pendingUpdateAfterPermission = info
            val cancelPermission = {
                pendingUpdateAfterPermission = null
                awaitingInstallPermission = false
            }
            showTvDialog(
                title = "Разрешите установку обновлений",
                message = "Android должен разрешить приложению Taproom Quiz устанавливать обновления. " +
                    "Откройте настройки, включите переключатель и вернитесь в приложение — " +
                    "загрузка начнётся автоматически.",
                positiveText = "Открыть настройки",
                onPositive = {
                    awaitingInstallPermission = true
                    try {
                        installer.openPermissionSettings()
                    } catch (e: Exception) {
                        awaitingInstallPermission = false
                        pendingUpdateAfterPermission = null
                        showUpdateError("Не удалось открыть настройки разрешений.")
                    }
                },
                negativeText = "Позже",
                onNegative = { cancelPermission() },
                onCancel = { cancelPermission() }
            )
            return
        }
        startUpdateDownload(info)
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        if (downloadInProgress || destroyed || isFinishing) return
        downloadInProgress = true

        val pad = dp(2)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(14), pad, 0)
        }
        val status = makeText("Загрузка обновления ${info.versionName}…", 17f, Palette.TEXT, weight = 500)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Palette.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.TRACK)
            isIndeterminate = info.size <= 0L
        }
        container.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        container.addView(
            progress,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply {
                topMargin = dp(16)
            }
        )
        val dialog = showTvDialog(
            title = "Обновление Taproom Quiz",
            message = null,
            positiveText = null,
            cancelable = false,
            content = container
        )

        updateManager.download(info, { percent ->
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                if (percent >= 0) {
                    progress.isIndeterminate = false
                    progress.progress = percent
                    status.text = "Загрузка обновления ${info.versionName}… $percent%"
                } else {
                    progress.isIndeterminate = true
                    status.text = "Загрузка обновления ${info.versionName}…"
                }
            }
        }, { result ->
            runOnUiThread {
                downloadInProgress = false
                try {
                    dialog.dismiss()
                } catch (_: Exception) {
                }
                if (destroyed || isFinishing) return@runOnUiThread
                result.fold(
                    onSuccess = { file ->
                        if (!installer.validatePackage(file, info)) {
                            showUpdateError("Файл обновления повреждён или не подходит для этого приложения.")
                        } else {
                            try {
                                installer.install(file)
                            } catch (e: Exception) {
                                Log.e(TAG, "Install failed", e)
                                showUpdateError(
                                    "Не удалось запустить установку: ${e.message ?: "неизвестная ошибка"}"
                                )
                            }
                        }
                    },
                    onFailure = { error ->
                        showUpdateError(
                            "Не удалось загрузить обновление: ${error.message ?: "нет связи с GitHub"}"
                        )
                    }
                )
            }
        })
    }

    private fun showInfoDialog(title: String, message: String) {
        if (destroyed || isFinishing) return
        showTvDialog(title = title, message = message, positiveText = "OK")
    }

    private fun showUpdateError(message: String) {
        if (destroyed || isFinishing) {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            return
        }
        showTvDialog(title = "Обновление", message = message, positiveText = "OK")
    }

    /**
     * TV-safe dialog built from plain views instead of the platform
     * AlertDialog: its width is capped to 82% of the screen and centred, and
     * the buttons are a two-column row of focusable TvButtons, so nothing is
     * ever cut off at the right edge on TVs with overscan.
     */
    private fun showTvDialog(
        title: String,
        message: String?,
        positiveText: String?,
        onPositive: (() -> Unit)? = null,
        negativeText: String? = null,
        onNegative: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
        cancelable: Boolean = true,
        focusNegative: Boolean = false,
        content: View? = null
    ): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(Palette.CARD, 22f, Palette.BORDER_LIGHT, 1.5f)
            setPadding(dp(28), dp(22), dp(28), dp(20))
        }
        val titleView = makeText(title, 25f, Palette.TEXT, bold = true, weight = 720)
        titleView.maxLines = 2
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        column.addView(
            titleView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        if (!message.isNullOrBlank()) {
            val messageView = makeText(message, 17f, Palette.SECONDARY, weight = 450)
            messageView.setLineSpacing(0f, 1.18f)
            column.addView(
                messageView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            )
        }
        if (content != null) {
            column.addView(
                content,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        var positiveButton: TvButton? = null
        var negativeButton: TvButton? = null
        if (positiveText != null || negativeText != null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (negativeText != null) {
                val negative = TvButton(this, negativeText, style = TvButtonStyle.SECONDARY) {
                    dialog.dismiss()
                    onNegative?.invoke()
                }
                negativeButton = negative
                row.addView(
                    negative,
                    LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(12) }
                )
            }
            if (positiveText != null) {
                val positive = TvButton(this, positiveText) {
                    dialog.dismiss()
                    onPositive?.invoke()
                }
                positiveButton = positive
                row.addView(
                    positive,
                    LinearLayout.LayoutParams(0, dp(50), 1f)
                )
            }
            column.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(20)
                }
            )
        }
        dialog.setContentView(column)
        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)
        dialog.setOnCancelListener { onCancel?.invoke() }
        dialog.setOnShowListener {
            val target = if (focusNegative && negativeButton != null) negativeButton else (positiveButton ?: negativeButton)
            target?.requestFocus()
        }
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0.65f)
            val width = minOf((resources.displayMetrics.widthPixels * 0.82f).toInt(), dp(680))
            window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            window.setGravity(Gravity.CENTER)
        }
        return dialog
    }

    // ------------------------------------------------------------------ misc

    private fun showAbortDialog() {
        showTvDialog(
            title = "Прервать игру?",
            message = "Текущая партия завершится, а игроки вернутся в лобби. " +
                "Использованные вопросы не будут повторяться.",
            positiveText = "Выйти в лобби",
            onPositive = { server?.abortToLobby() },
            negativeText = "Продолжить",
            focusNegative = true
        )
    }

    private companion object {
        const val TAG = "TaproomQuiz"
        const val SOUND_PREFS = "quiz_settings"
        const val KEY_SOUND_ENABLED = "sound_enabled"
        val GAME_CONFIG = GameConfig()
    }
}
