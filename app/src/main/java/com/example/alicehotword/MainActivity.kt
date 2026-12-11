package com.example.alicehotword

import android.Manifest
import android.app.AlertDialog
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
        }

        // Кнопка выбора приложения
        findViewById<Button>(R.id.btnSelectApp).setOnClickListener {
            showAppSelectionDialog()
        }

        ensurePermissions()
    }

    private fun showAppSelectionDialog() {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null)
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER)
        
        // Получаем список всех приложений с иконками на рабочем столе
        val resolvedInfos = pm.queryIntentActivities(mainIntent, 0)
        resolvedInfos.sortBy { it.loadLabel(pm).toString() }

        val appNames = mutableListOf<String>()
        val packageNames = mutableListOf<String>()

        for (info in resolvedInfos) {
            val appName = info.loadLabel(pm).toString()
            val pkgName = info.activityInfo.packageName
            if (pkgName != packageName) { // Исключаем наше приложение
                appNames.add(appName)
                packageNames.add(pkgName)
            }
        }

        val builder = AlertDialog.Builder(this)
        builder.setTitle("Выберите приложение")
        builder.setItems(appNames.toTypedArray()) { _, which ->
            val selectedPkg = packageNames[which]
            val selectedName = appNames[which]
            etPackage.setText(selectedPkg)
            Toast.makeText(this, "Выбрано: $selectedName", Toast.LENGTH_SHORT).show()
        }
        builder.show()
    }

    private fun savePrefs() {
        getSharedPreferences("hotword", MODE_PRIVATE).edit()
            .putString("keyword", etKeyword.text.toString().ifBlank { "алиса" }.lowercase().trim())
            .putString("package", etPackage.text.toString().ifBlank { "com.yandex.alice" }.trim())
            .apply()
    }

    private fun ensurePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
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
        if (requestCode == REQ_MIC && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startHotwordService()
        }
    }
}
