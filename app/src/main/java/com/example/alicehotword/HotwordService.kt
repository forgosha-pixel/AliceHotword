package com.example.alicehotword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

class HotwordService : Service() {

    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var running = false
    private var pausedUntil = 0L
    private var keyword = "алиса"
    private var targetPackage = "ru.yandex.searchplugin"

    // Переменные для сохранения громкости
    private var oldMusicVol = 0
    private var oldSysVol = 0
    private var oldNotifVol = 0

    companion object {
        private const val TAG = "HotwordService"
        private const val CHANNEL_ID = "hotword_channel"
        private const val NOTIF_ID = 1
        // Теперь ждем 45 секунд, чтобы Алиса успела ответить
        private const val PAUSE_AFTER_LAUNCH_MS = 45_000L 
        private const val RESTART_DELAY_MS = 500L
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        keyword = prefs.getString("keyword", "алиса") ?: "алиса"
        targetPackage = prefs.getString("package", "ru.yandex.searchplugin") ?: "ru.yandex.searchplugin"

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        createChannel()
        startForeground(NOTIF_ID, buildNotification())

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AliceHotword::wl").apply {
            setReferenceCounted(false)
            acquire()
        }

        initRecognizer()
        running = true
        listen()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hotword", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setContentTitle("Слушаю «$keyword»")
            .setContentText("Скажи ключевое слово для запуска")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun initRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            
            override fun onError(error: Int) {
                unmuteBeep()
                if (running) scheduleNext(RESTART_DELAY_MS)
            }
            
            override fun onResults(results: Bundle?) {
                unmuteBeep()
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text != null && matches(text)) trigger()
                else if (running) scheduleNext(RESTART_DELAY_MS)
            }
            
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text != null && matches(text)) {
                    unmuteBeep()
                    trigger()
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun matches(text: String): Boolean = text.lowercase().contains(keyword)

    private fun listen() {
        if (!running || recognizer == null) return
        if (System.currentTimeMillis() < pausedUntil) {
            scheduleNext(RESTART_DELAY_MS); return
        }
        
        muteBeep() // Заглушаем звук ПЕРЕД включением микрофона
        
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            
            // Отключаем системный писк (работает на новых Android)
            putExtra("android.speech.extra.DISABLE_SOUND", true)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            unmuteBeep()
            scheduleNext(RESTART_DELAY_MS)
        }
    }

    private fun trigger() {
        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_LAUNCH_MS
        try { recognizer?.stopListening() } catch (_: Exception) {}

        // 1. Будим экран планшета
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or
            PowerManager.ACQUIRE_CAUSES_WAKEUP or
            PowerManager.ON_AFTER_RELEASE,
            "AliceHotword::ScreenOn"
        )
        screenWakeLock.acquire(5000) // Держим экран включенным 5 секунд

        // 2. Запускаем Алису
        val launch = packageManager.getLaunchIntentForPackage(targetPackage)
        if (launch != null) {
            launch.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or 
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            try { startActivity(launch) } catch (e: Exception) { Log.e(TAG, "launch failed", e) }
        } else {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://yandex.ru/search/?text=$keyword")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { startActivity(web) } catch (_: Exception) {}
        }
        scheduleNext(PAUSE_AFTER_LAUNCH_MS)
    }

    private fun scheduleNext(delayMs: Long) {
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            if (!running) return@postDelayed
            try { recognizer?.cancel() } catch (_: Exception) {}
            listen()
        }, delayMs)
    }

    // --- УЛУЧШЕННЫЕ ФУНКЦИИ ДЛЯ ОТКЛЮЧЕНИЯ ЗВУКОВ ---
    private fun muteBeep() {
        try {
            oldMusicVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            oldSysVol = audioManager?.getStreamVolume(AudioManager.STREAM_SYSTEM) ?: 0
            oldNotifVol = audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 0

            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            audioManager?.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)
            audioManager?.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        } catch (e: Exception) {}
    }

    private fun unmuteBeep() {
        handler.postDelayed({
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, oldMusicVol, 0)
                audioManager?.setStreamVolume(AudioManager.STREAM_SYSTEM, oldSysVol, 0)
                audioManager?.setStreamVolume(AudioManager.STREAM_NOTIFICATION, oldNotifVol, 0)
            } catch (e: Exception) {}
        }, 500) // Небольшая задержка, чтобы писк прошел в тишине
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        unmuteBeep()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
