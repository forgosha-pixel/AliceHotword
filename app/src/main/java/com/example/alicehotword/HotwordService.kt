package com.example.alicehotword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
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

    companion object {
        private const val TAG = "HotwordService"
        private const val CHANNEL_ID = "hotword_channel"
        private const val NOTIF_ID = 1
        private const val PAUSE_AFTER_LAUNCH_MS = 45_000L
        private const val SAMPLE_RATE = 16000.0f
        // Ссылка на скачивание модели
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        // Имя папки, которая получится после распаковки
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

        // Запускаем в отдельном потоке, чтобы не вешать интерфейс
        Thread {
            initVosk()
        }.start()
        running = true
    }

    private fun initVosk() {
        try {
            val modelDir = File(filesDir, MODEL_FOLDER_NAME)
            // Проверяем, скачана ли уже модель
            if (!modelDir.exists() || modelDir.listFiles().isNullOrEmpty()) {
                updateNotification("Скачивание модели...")
                downloadAndUnzipModel(modelDir)
            }

            updateNotification("Загрузка модели...")
            model = Model(modelDir.absolutePath)
            recognizer = Recognizer(model, SAMPLE_RATE)
            startListening()
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка инициализации Vosk", e)
            updateNotification("Ошибка: не удалось загрузить модель")
        }
    }

    private fun downloadAndUnzipModel(targetDir: File) {
        val zipFile = File(filesDir, "model.zip")
        // 1. Скачивание
        val url = URL(MODEL_URL)
        val connection = url.openConnection() as HttpURLConnection
        connection.connect()
        val input = connection.inputStream
        val output = FileOutputStream(zipFile)
        input.copyTo(output)
        output.close()
        input.close()

        // 2. Распаковка
        val zipInputStream = ZipInputStream(FileInputStream(zipFile))
        var entry = zipInputStream.nextEntry
        val buffer = ByteArray(1024)
        while (entry != null) {
            val fileName = entry.name
            // Пропускаем корневую папку, чтобы распаковать содержимое сразу в targetDir
            if (!entry.isDirectory && fileName.contains("/")) {
                val newFileName = fileName.substringAfter("/") // Берем только часть после первой папки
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
        zipFile.delete() // Удаляем архив после распаковки
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val n = buildNotification(text)
        nm.notify(NOTIF_ID, n)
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
        return b.setContentTitle("Слушаю «$keyword»")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun startListening() {
        if (!running || recognizer == null) return
        if (System.currentTimeMillis() < pausedUntil) {
            handler.postDelayed({ startListening() }, 500)
            return
        }

        try {
            speechService = SpeechService(recognizer, SAMPLE_RATE)
            speechService?.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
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
                        speechService?.stop()
                        startListening()
                    }
                }
                override fun onError(exception: Exception?) {
                    Log.e(TAG, "Ошибка Vosk", exception)
                    handler.postDelayed({
                        if (running) {
                            speechService?.stop()
                            startListening()
                        }
                    }, 1000)
                }
                override fun onTimeout() {
                    if (running && System.currentTimeMillis() >= pausedUntil) {
                        speechService?.stop()
                        startListening()
                    }
                }
            })
        } catch (e: IOException) {
            Log.e(TAG, "Не удалось запустить SpeechService", e)
        }
    }

    private fun trigger() {
        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_LAUNCH_MS
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "AliceHotword::ScreenOn"
        )
        screenWakeLock.acquire(5000)

        val launch = packageManager.getLaunchIntentForPackage(targetPackage)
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
                speechService?.stop()
                startListening()
            }
        }, PAUSE_AFTER_LAUNCH_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        speechService?.stop()
        speechService?.shutdown()
        recognizer?.close()
        model?.close()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
