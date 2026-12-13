package com.example.alicehotword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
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

    private var keyword = "алиса"
    private var targetPackage = "com.yandex.alice"
    private var audioManager: AudioManager? = null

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
        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        keyword = prefs.getString("keyword", "алиса") ?: "алиса"
        targetPackage = prefs.getString("package", "com.yandex.alice") ?: "com.yandex.alice"

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannels()
        startForeground(NOTIF_ID, buildNotification("Подготовка..."))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AliceHotword::wl").apply {
            setReferenceCounted(false)
            acquire()
        }

        Thread {
            initVosk()
        }.start()
        running = true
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
            val wakeupChannel = NotificationChannel(WAKEUP_CHANNEL_ID, "WakeUp", NotificationManager.IMPORTANCE_HIGH).apply {
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(wakeupChannel)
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

    private fun startListening() {
        if (!running || model == null || isListening) return
        
        if (System.currentTimeMillis() < pausedUntil) {
            val timeLeft = pausedUntil - System.currentTimeMillis()
            handler.postDelayed({ startListening() }, timeLeft + 500)
            return
        }

        stopListening() 
        audioManager?.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)

        try {
            recognizer = Recognizer(model, SAMPLE_RATE)
            speechService = SpeechService(recognizer, SAMPLE_RATE)
            isListening = true
            
            speechService?.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("partial", "").lowercase()
                            if (text.contains(keyword)) trigger()
                        } catch (e: Exception) {}
                    }
                }
                override fun onResult(hypothesis: String?) {
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("text", "").lowercase()
                            if (text.contains(keyword)) trigger()
                        } catch (e: Exception) {}
                    }
                }
                override fun onFinalResult(hypothesis: String?) {
                    if (running && System.currentTimeMillis() >= pausedUntil) {
                        stopListening()
                        startListening()
                    }
                }
                override fun onError(exception: Exception?) {
                    isListening = false
                    handler.postDelayed({ 
                        stopListening()
                        startListening() 
                    }, 2000)
                }
                override fun onTimeout() {
                    if (running && System.currentTimeMillis() >= pausedUntil) {
                        stopListening()
                        startListening()
                    }
                }
            })
            updateNotification("Слушаю «$keyword»")
        } catch (e: Exception) {
            isListening = false
            handler.postDelayed({ startListening() }, 2000)
        }
    }

    private fun trigger() {
        stopListening()
        audioManager?.abandonAudioFocus(null)
        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_LAUNCH_MS
        
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "AliceHotword::ScreenOn"
        )
        screenWakeLock.acquire(5000)

        var launchPackageName: String? = null
        val packagesToTry = listOf(
            targetPackage,
            "com.yandex.alice", 
            "ru.yandex.searchplugin", 
            "com.yandex.browser",
            "com.yandex.aliceapp"
        )
        
        for (pkg in packagesToTry) {
            if (packageManager.getLaunchIntentForPackage(pkg) != null) {
                launchPackageName = pkg
                break
            }
        }

        if (launchPackageName != null) {
            showFullScreenNotification(launchPackageName)
        } else {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://yandex.ru/search/?text=$keyword")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { startActivity(web) } catch (_: Exception) {}
        }
        
        updateNotification("Запущено! Отдыхаю...")
        handler.postDelayed({ if (running) startListening() }, PAUSE_AFTER_LAUNCH_MS)
    }

    private fun showFullScreenNotification(targetPkg: String) {
        val launchIntent = Intent(this, WakeUpActivity::class.java).apply {
            putExtra("TARGET_PKG", targetPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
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
            .setContentText("Открываю $targetPkg...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setFullScreenIntent(pendingIntent, true)
            .setAutoCancel(true)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(WAKEUP_NOTIF_ID, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        stopListening()
        try { model?.close() } catch (e: Exception) {}
        model = null
        audioManager?.abandonAudioFocus(null)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
