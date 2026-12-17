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
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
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
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class HotwordService : Service() {

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false
    private var isRecording = false
    private var pausedUntil = 0L

    private var audioManager: AudioManager? = null
    private var overlayView: View? = null
    private val commands = mutableListOf<Pair<String, String>>()

    companion object {
        private const val TAG = "HotwordService"
        private const val CHANNEL_ID = "hotword_channel"
        private const val WAKEUP_CHANNEL_ID = "wakeup_channel"
        private const val NOTIF_ID = 1
        private const val WAKEUP_NOTIF_ID = 2
        private const val PAUSE_AFTER_LAUNCH_MS = 3500L
        private const val SAMPLE_RATE = 16000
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

        running = true
        Thread { initVosk() }.start()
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
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add permanent overlay", e)
            }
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
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
            startRawRecording()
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

    private fun startRawRecording() {
        if (isRecording) return

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf * 2, 8192)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        // ✅ ВОТ ЗДЕСЬ AudioAttributes передаются в AudioRecord.Builder
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setAudioAttributes(attrs)  // ← метод принадлежит AudioRecord.Builder
            .build()

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord не инициализирован")
            updateNotification("Ошибка микрофона")
            handler.postDelayed({ if (running) startRawRecording() }, 3000)
            return
        }

        audioRecord?.startRecording()
        isRecording = true
        updateNotification("Слушаю команды...")

        recordingThread = Thread {
            val buffer = ByteArray(bufSize)
            while (running && isRecording) {
                val read = try {
                    audioRecord?.read(buffer, 0, buffer.size) ?: -1
                } catch (e: Exception) {
                    Log.e(TAG, "Ошибка чтения AudioRecord", e)
                    -1
                }

                if (read > 0) {
                    val rec = recognizer ?: continue
                    try {
                        val isFinal = rec.acceptWaveForm(buffer, read)
                        val jsonText = if (isFinal) rec.result else rec.partialResult
                        val obj = JSONObject(jsonText)
                        val text = if (isFinal) obj.optString("text", "") else obj.optString("partial", "")

                        if (text.isNotEmpty() && System.currentTimeMillis() >= pausedUntil) {
                            val pkg = findMatch(text)
                            if (pkg != null) {
                                try { rec.reset() } catch (_: Exception) {}
                                handler.post { trigger(pkg) }
                            } else if (isFinal) {
                                updateNotification("Слышу: $text")
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Ошибка распознавания", e)
                    }
                } else if (read < 0) {
                    Thread.sleep(50)
                }
            }
        }.apply { start() }
    }

    private fun findMatch(text: String): String? {
        val normalized = normalize(text)
        for ((phrase, pkg) in commands) {
            if (normalized.contains(phrase)) return pkg
        }
        return null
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

    private fun trigger(targetPkg: String) {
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
            } else if (!isRecording) {
                startRawRecording()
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
        isRecording = false
        handler.removeCallbacksAndMessages(null)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {}
        audioRecord = null
        try { recognizer?.close() } catch (e: Exception) {}
        recognizer = null
        try { model?.close() } catch (e: Exception) {}
        model = null
        removeInvisibleOverlay()
        audioManager?.abandonAudioFocus(null)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
