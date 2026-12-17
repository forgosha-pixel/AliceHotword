package com.example.alicehotword

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class HotwordService : Service() {

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var recognizer: Recognizer? = null

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false
    private var pausedUntil = 0L
    private var isListening = false
    private var errorCount = 0

    private var audioManager: AudioManager? = null
    private var overlayView: View? = null
    private val commands = mutableListOf<Pair<String, String>>()

    companion object {
        private const val TAG = "HotwordService"
        private const val CHANNEL_ID = "hotword_channel"
        private const val WAKEUP_CHANNEL_ID = "wakeup_channel"
        private const val NOTIF_ID = 1
        private const val WAKEUP_NOTIF_ID = 2
        private const val PAUSE_AFTER_LAUNCH_MS = 3000L
        private const val SAMPLE_RATE = 16000.0f
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        private const val MODEL_FOLDER_NAME = "vosk-model-small-ru-0.22"
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        loadCommands()
        createChannels()

        val notif = buildNotification("Подготовка...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AliceHotword::wl").apply {
            setReferenceCounted(false)
            acquire()
        }

        setupInvisibleOverlay()

        Thread { initVosk() }.start()
        running = true
    }

    private fun setupInvisibleOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val v = View(this)
                v.setBackgroundColor(Color.argb(1, 0, 0, 0))
                val params = WindowManager.LayoutParams(
                    4, 4,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                    alpha = 0.01f
                }
                wm.addView(v, params)
                overlayView = v
                Log.d(TAG, "Permanent invisible overlay added")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add permanent overlay", e)
            }
        } else {
            Log.w(TAG, "No SYSTEM_ALERT_WINDOW permission")
        }
    }

    private fun removeInvisibleOverlay() {
        overlayView?.let {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeView(it)
            } catch (e: Exception) {}
        }
        overlayView = null
    }

    private fun normalize(s: String): String {
        return s.lowercase()
            .replace("ё", "е")
            .replace("ы", "и")
            .filter { it.isLetterOrDigit() }
    }

    private fun loadCommands() {
        commands.clear()
        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        val json = prefs.getString("commands_v1", "[]")
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val phrase = normalize(obj.getString("phrase"))
                val pkg = obj.getString("pkg").trim()
                if (phrase.isNotEmpty() && pkg.isNotEmpty()) {
                    commands.add(phrase to pkg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка чтения команд", e)
        }
    }

    private fun initVosk() {
        try {
            val modelDir = File(filesDir, MODEL_FOLDER_NAME)
            if (!modelDir.exists() || modelDir.listFiles().isNullOrEmpty()) {
                updateNotification("Скачивание модели (45 МБ)...")
                downloadAndUnzipModel(modelDir)
            }
            updateNotification("Загрузка модели в память...")
            model = Model(modelDir.absolutePath)
            handler.post { startListening() }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка инициализации Vosk", e)
            updateNotification("Ошибка: не удалось загрузить модель")
        }
    }

    private fun downloadAndUnzipModel(targetDir: File) {
        val zipFile = File(filesDir, "model.zip")
        val url = URL(MODEL_URL)
        val connection = url.openConnection() as HttpURLConnection
        connection.connect()
        val input = connection.inputStream
        val output = FileOutputStream(zipFile)
        input.copyTo(output)
        output.close()
        input.close()

        val zipInputStream = ZipInputStream(FileInputStream(zipFile))
        var entry = zipInputStream.nextEntry
        val buffer = ByteArray(8192)
        while (entry != null) {
            val fileName = entry.name
            if (!entry.isDirectory && fileName.contains("/")) {
                val newFileName = fileName.substringAfter("/")
                if (newFileName.isNotEmpty()) {
                    val newFile = File(targetDir, newFileName)
                    newFile.parentFile?.mkdirs()
                    val fileOutput = FileOutputStream(newFile)
                    var len: Int
                    while (zipInputStream.read(buffer).also { len = it } > 0) {
                        fileOutput.write(buffer, 0, len)
                    }
                    fileOutput.close()
                }
            }
            zipInputStream.closeEntry()
            entry = zipInputStream.nextEntry
        }
        zipInputStream.close()
        zipFile.delete()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hotword", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(WAKEUP_CHANNEL_ID, "WakeUp", NotificationManager.IMPORTANCE_HIGH).apply {
                    setBypassDnd(true)
                }
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setContentTitle("Голосовой запуск")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun stopListening() {
        if (!isListening) return
        isListening = false
        try { speechService?.stop() } catch (e: Exception) {}
        try { speechService?.shutdown() } catch (e: Exception) {}
        speechService = null
        try { recognizer?.close() } catch (e: Exception) {}
        recognizer = null
    }

    private fun findMatch(text: String): String? {
        val normalized = normalize(text)
        for ((phrase, pkg) in commands) {
            if (normalized.contains(phrase)) return pkg
        }
        return null
    }

    private fun startListening() {
        if (!running || model == null || isListening) return

        if (System.currentTimeMillis() < pausedUntil) {
            val timeLeft = pausedUntil - System.currentTimeMillis()
            handler.postDelayed({ startListening() }, timeLeft + 500)
            return
        }

        stopListening()

        try {
            recognizer = Recognizer(model, SAMPLE_RATE)
            speechService = SpeechService(recognizer, SAMPLE_RATE)
            isListening = true
            errorCount = 0

            speechService?.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("partial", "")
                            if (System.currentTimeMillis() < pausedUntil) return
                            val pkg = findMatch(text)
                            if (pkg != null) {
                                trigger(pkg)
                            } else if (text.isNotEmpty()) {
                                updateNotification("Слышу: $text")
                            }
                        } catch (e: Exception) {}
                    }
                }

                override fun onResult(hypothesis: String?) {
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("text", "")
                            if (System.currentTimeMillis() < pausedUntil) return
                            val pkg = findMatch(text)
                            if (pkg != null) trigger(pkg)
                        } catch (e: Exception) {}
                    }
                }

                override fun onFinalResult(hypothesis: String?) {
                    // Vosk завершил распознавание и остановился
                    var matchedPkg: String? = null
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("text", "")
                            if (System.currentTimeMillis() >= pausedUntil) {
                                matchedPkg = findMatch(text)
                            }
                        } catch (e: Exception) {}
                    }
                    stopListening()
                    if (matchedPkg != null) {
                        trigger(matchedPkg)
                    } else if (running) {
                        val delay = if (System.currentTimeMillis() < pausedUntil) {
                            pausedUntil - System.currentTimeMillis() + 500
                        } else {
                            300L
                        }
                        handler.postDelayed({ if (running) startListening() }, delay)
                    }
                }

                override fun onError(exception: Exception?) {
                    Log.e(TAG, "Ошибка Vosk: ${exception?.message}")
                    isListening = false
                    errorCount++
                    val delay = when {
                        errorCount > 5 -> 10000L
                        errorCount > 3 -> 5000L
                        else -> 2000L
                    }
                    updateNotification("Сбой микрофона (попытка $errorCount). Жду ${delay/1000} сек...")
                    handler.postDelayed({
                        stopListening()
                        startListening()
                    }, delay)
                }

                override fun onTimeout() {
                    stopListening()
                    if (running) {
                        val delay = if (System.currentTimeMillis() < pausedUntil) {
                            pausedUntil - System.currentTimeMillis() + 500
                        } else {
                            300L
                        }
                        handler.postDelayed({ if (running) startListening() }, delay)
                    }
                }
            })
            updateNotification("Слушаю команды...")
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запустить SpeechService", e)
            isListening = false
            handler.postDelayed({ startListening() }, 2000)
        }
    }

    private fun trigger(targetPkg: String) {
        // НЕ останавливаем Vosk! Просто ставим паузу, чтобы не сработать на эхо
        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_LAUNCH_MS

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "AliceHotword::ScreenOn"
        )
        screenWakeLock.acquire(5000)

        if (pm.isInteractive) {
            launchDirect(targetPkg)
        } else {
            showFullScreenNotification(targetPkg)
        }

        updateNotification("Запущено: $targetPkg. Слушаю дальше...")
    }

    private fun launchDirect(targetPkg: String) {
        val wakeIntent = Intent(this, WakeUpActivity::class.java).apply {
            putExtra("TARGET_PKG", targetPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        if (overlayView != null) {
            try {
                startActivity(wakeIntent)
                Log.d(TAG, "Direct start via permanent overlay")
                return
            } catch (e: Exception) {
                Log.e(TAG, "Direct start failed", e)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val tempOverlay = View(this)
                tempOverlay.setBackgroundColor(Color.argb(1, 0, 0, 0))
                val params = WindowManager.LayoutParams(
                    4, 4,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                )
                try { wm.addView(tempOverlay, params) } catch (e: Exception) {}

                handler.postDelayed({
                    try { startActivity(wakeIntent) } catch (e: Exception) {
                        Log.e(TAG, "Delayed start failed", e)
                        showFullScreenNotification(targetPkg)
                    }
                    handler.postDelayed({
                        try { wm.removeView(tempOverlay) } catch (e: Exception) {}
                    }, 3000)
                }, 400)
            } else {
                startActivity(wakeIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback launch failed", e)
            showFullScreenNotification(targetPkg)
        }
    }

    private fun showFullScreenNotification(targetPkg: String) {
        val launchIntent = Intent(this, WakeUpActivity::class.java).apply {
            putExtra("TARGET_PKG", targetPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val pendingIntent = PendingIntent.getActivity(
            this, targetPkg.hashCode(), launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, WAKEUP_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = b
            .setContentTitle("Активация")
            .setContentText("Открываю приложение...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setFullScreenIntent(pendingIntent, true)
            .setAutoCancel(true)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(WAKEUP_NOTIF_ID, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        loadCommands()
        if (!running) {
            running = true
            if (model == null) {
                Thread { initVosk() }.start()
            } else {
                startListening()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val restartIntent = Intent(applicationContext, HotwordService::class.java)
        val pendingIntent = PendingIntent.getService(
            this, 1, restartIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.set(
            AlarmManager.ELAPSED_REALTIME,
            android.os.SystemClock.elapsedRealtime() + 1000,
            pendingIntent
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        stopListening()
        removeInvisibleOverlay()
        try { model?.close() } catch (e: Exception) {}
        model = null
        audioManager?.abandonAudioFocus(null)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
