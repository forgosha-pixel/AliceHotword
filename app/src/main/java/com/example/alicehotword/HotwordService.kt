package com.example.alicehotword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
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

    private var keyword = "алиса"
    private var targetPackage = "com.yandex.alice"
    private var restartCounter = 0

    companion object {
        private const val TAG = "HotwordService"
        private const val CHANNEL_ID = "hotword_channel"
        private const val NOTIF_ID = 1
        private const val PAUSE_AFTER_LAUNCH_MS = 45_000L
        private const val SAMPLE_RATE = 16000.0f
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        private const val MODEL_FOLDER_NAME = "vosk-model-small-ru-0.22"
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        keyword = prefs.getString("keyword", "алиса") ?: "алиса"
        targetPackage = prefs.getString("package", "com.yandex.alice") ?: "com.yandex.alice"

        createChannel()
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
            recognizer = Recognizer(model, SAMPLE_RATE)
            startListening()
            updateNotification("Слушаю «$keyword»")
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

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hotword", NotificationManager.IMPORTANCE_LOW)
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

    private fun startListening() {
        if (!running || model == null) return
        
        if (System.currentTimeMillis() < pausedUntil) {
            val timeLeft = pausedUntil - System.currentTimeMillis()
            handler.postDelayed({ startListening() }, timeLeft)
            return
        }

        // Принудительно освобождаем микрофон
        try {
            speechService?.stop()
            speechService?.shutdown()
            speechService = null
        } catch (e: Exception) {}

        try {
            recognizer?.close()
            recognizer = Recognizer(model, SAMPLE_RATE)
            
            speechService = SpeechService(recognizer, SAMPLE_RATE)
            speechService?.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    restartCounter = 0
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("partial", "").lowercase()
                            if (text.contains(keyword)) {
                                speechService?.stop()
                                trigger()
                            }
                        } catch (e: Exception) {}
                    }
                }
                override fun onResult(hypothesis: String?) {
                    restartCounter = 0
                    if (hypothesis != null) {
                        try {
                            val json = JSONObject(hypothesis)
                            val text = json.optString("text", "").lowercase()
                            if (text.contains(keyword)) {
                                speechService?.stop()
                                trigger()
                            }
                        } catch (e: Exception) {}
                    }
                }
                override fun onFinalResult(hypothesis: String?) {
                    if (running && System.currentTimeMillis() >= pausedUntil) {
                        startListening()
                    }
                }
                override fun onError(exception: Exception?) {
                    Log.e(TAG, "Ошибка Vosk", exception)
                    updateNotification("Ошибка микрофона, перезапуск...")
                    handleRestart()
                }
                override fun onTimeout() {
                    if (running && System.currentTimeMillis() >= pausedUntil) {
                        startListening()
                    }
                }
            })
            updateNotification("Слушаю «$keyword»")
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запустить SpeechService", e)
            updateNotification("Ошибка запуска Vosk")
            handleRestart()
        }
    }

    private fun handleRestart() {
        restartCounter++
        val delay = if (restartCounter > 5) 5000L else 1000L
        handler.postDelayed({
            if (running) {
                startListening()
            }
        }, delay)
    }

    private fun trigger() {
        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_LAUNCH_MS
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "AliceHotword::ScreenOn"
        )
        screenWakeLock.acquire(5000)

        var launch: Intent? = null
        val packagesToTry = listOf(
            "com.yandex.alice", 
            "ru.yandex.searchplugin", 
            "com.yandex.aliceapp",
            targetPackage
        )
        
        for (pkg in packagesToTry) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                launch = intent
                break
            }
        }

        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            try { startActivity(launch) } catch (e: Exception) { Log.e(TAG, "launch failed", e) }
        } else {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://yandex.ru/search/?text=$keyword")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { startActivity(web) } catch (_: Exception) {}
        }
        
        handler.postDelayed({
            if (running) {
                startListening()
            }
        }, PAUSE_AFTER_LAUNCH_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        // ЖЕСТКО ВЫГРУЖАЕМ ВСЕ РЕСУРСЫ
        try {
            speechService?.stop()
            speechService?.shutdown()
            speechService = null
        } catch (e: Exception) {}
        try {
            recognizer?.close()
            recognizer = null
        } catch (e: Exception) {}
        try {
            model?.close()
            model = null
        } catch (e: Exception) {}
        
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
