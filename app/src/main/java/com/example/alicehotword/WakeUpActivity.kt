package com.example.alicehotword

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity

class WakeUpActivity : AppCompatActivity() {

    private var appLaunched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // ВАЖНО: Вызываем это ДО super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        )

        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            keyguardManager.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    launchTargetApp()
                }
                override fun onDismissError() {
                    launchTargetApp()
                }
                override fun onDismissCancelled() {
                    launchTargetApp()
                }
            })
        } else {
            launchTargetApp()
        }

        // Страховка: если коллбэк не сработал, запускаем принудительно через 1.5 секунды
        Handler(Looper.getMainLooper()).postDelayed({
            launchTargetApp()
        }, 1500)
    }

    private fun launchTargetApp() {
        if (appLaunched) return
        appLaunched = true

        val targetPkg = intent.getStringExtra("TARGET_PKG")
        if (targetPkg != null) {
            val launch = packageManager.getLaunchIntentForPackage(targetPkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                try {
                    startActivity(launch)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        finish()
    }
}
