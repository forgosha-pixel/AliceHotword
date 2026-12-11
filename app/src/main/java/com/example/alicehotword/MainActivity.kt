package com.example.alicehotword

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var etKeyword: EditText
    private lateinit var etPackage: EditText
    private lateinit var tvStatus: TextView

    private val REQ_MIC = 101
    private val REQ_NOTIF = 102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etKeyword = findViewById(R.id.etKeyword)
        etPackage = findViewById(R.id.etPackage)
        tvStatus = findViewById(R.id.tvStatus)

        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        etKeyword.setText(prefs.getString("keyword", "алиса"))
        etPackage.setText(prefs.getString("package", "com.yandex.alice"))

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            savePrefs()
            ensurePermissionsAndStart()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, HotwordService::class.java))
            tvStatus.text = "Остановлено"
            Toast.makeText(this, "Сервис остановлен", Toast.LENGTH_SHORT).show()
        }

        ensurePermissions()
    }

    private fun savePrefs() {
        getSharedPreferences("hotword", MODE_PRIVATE).edit()
            .putString("keyword", etKeyword.text.toString().ifBlank { "алиса" }.lowercase().trim())
            .putString("package", etPackage.text.toString().ifBlank { "com.yandex.alice" }.trim())
            .apply()
    }

    private fun ensurePermissions() {
        val permissions = mutableListOf<String>()
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (permissions.isNotEmpty()) {
            requestPermissions(permissions.toTypedArray(), REQ_MIC)
        }
    }

    private fun ensurePermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        } else {
            startHotwordService()
        }
    }

    private fun startHotwordService() {
        val intent = Intent(this, HotwordService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvStatus.text = "Слушаю «${etKeyword.text}» — говори"
        Toast.makeText(this, "Сервис запущен", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // Если дали микрофон, проверяем уведомления
                ensurePermissionsAndStart()
            } else {
                tvStatus.text = "Нет разрешения на микрофон"
            }
        }
    }
}
