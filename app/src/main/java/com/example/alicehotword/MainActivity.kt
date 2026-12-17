package com.example.alicehotword

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var etKeyword: EditText
    private lateinit var etPackage: EditText
    private lateinit var tvStatus: TextView
    private lateinit var commandsContainer: LinearLayout

    private val REQ_MIC = 101
    private val REQ_OVERLAY = 102

    private val commands = mutableListOf<Pair<String, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etKeyword = findViewById(R.id.etKeyword)
        etPackage = findViewById(R.id.etPackage)
        tvStatus = findViewById(R.id.tvStatus)
        commandsContainer = findViewById(R.id.commandsContainer)

        loadCommands()
        renderCommands()

        findViewById<Button>(R.id.btnSelectApp).setOnClickListener {
            showAppSelectionDialog()
        }
        findViewById<Button>(R.id.btnAddCommand).setOnClickListener {
            addCommand()
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            saveCommands()
            checkPermissionsAndStart()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, HotwordService::class.java))
            tvStatus.text = "Остановлено"
        }

        ensureMicPermission()
    }

    private fun loadCommands() {
        val prefs = getSharedPreferences("hotword", MODE_PRIVATE)
        val json = prefs.getString("commands_v1", "[]")
        commands.clear()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val phrase = obj.getString("phrase").lowercase().trim()
                val pkg = obj.getString("pkg").trim()
                if (phrase.isNotEmpty() && pkg.isNotEmpty()) {
                    commands.add(phrase to pkg)
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun saveCommands() {
        val arr = JSONArray()
        for ((phrase, pkg) in commands) {
            val obj = JSONObject()
            obj.put("phrase", phrase)
            obj.put("pkg", pkg)
            arr.put(obj)
        }
        getSharedPreferences("hotword", MODE_PRIVATE).edit()
            .putString("commands_v1", arr.toString())
            .apply()
    }

    private fun renderCommands() {
        commandsContainer.removeAllViews()
        if (commands.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Команды не добавлены"
                setPadding(0, 8, 0, 8)
            }
            commandsContainer.addView(tv)
            return
        }
        for ((index, cmd) in commands.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 8, 0, 8)
            }
            val tv = TextView(this).apply {
                text = "«${cmd.first}» → ${cmd.second}"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnDel = Button(this).apply {
                text = "X"
                setOnClickListener {
                    commands.removeAt(index)
                    saveCommands()
                    renderCommands()
                }
            }
            row.addView(tv)
            row.addView(btnDel)
            commandsContainer.addView(row)
        }
    }

    private fun addCommand() {
        val phrase = etKeyword.text.toString().lowercase().trim()
        val pkg = etPackage.text.toString().trim()
        if (phrase.isEmpty() || pkg.isEmpty()) {
            Toast.makeText(this, "Введите фразу и выберите приложение", Toast.LENGTH_SHORT).show()
            return
        }
        val existingIndex = commands.indexOfFirst { it.first == phrase }
        if (existingIndex >= 0) {
            commands[existingIndex] = phrase to pkg
        } else {
            commands.add(phrase to pkg)
        }
        saveCommands()
        renderCommands()
        etKeyword.setText("")
        Toast.makeText(this, "Команда добавлена", Toast.LENGTH_SHORT).show()
    }

    private fun showAppSelectionDialog() {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null)
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER)
        val resolvedInfos = pm.queryIntentActivities(mainIntent, 0)
        resolvedInfos.sortBy { it.loadLabel(pm).toString() }

        val appNames = mutableListOf<String>()
        val packageNames = mutableListOf<String>()

        for (info in resolvedInfos) {
            val appName = info.loadLabel(pm).toString()
            val pkgName = info.activityInfo.packageName
            if (pkgName != packageName) {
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

    private fun checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Нужно разрешение 'Поверх других приложений'!", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivityForResult(intent, REQ_OVERLAY)
            return
        }

        if (commands.isEmpty()) {
            val phrase = etKeyword.text.toString().lowercase().trim()
            val pkg = etPackage.text.toString().trim()
            if (phrase.isNotEmpty() && pkg.isNotEmpty()) {
                commands.add(phrase to pkg)
                saveCommands()
                renderCommands()
            } else {
                Toast.makeText(this, "Добавьте хотя бы одну команду", Toast.LENGTH_SHORT).show()
                return
            }
        }

        startHotwordService()
    }

    private fun ensureMicPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    private fun startHotwordService() {
        val intent = Intent(this, HotwordService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvStatus.text = "Слушаю команды..."
        Toast.makeText(this, "Сервис запущен", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            checkPermissionsAndStart()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                checkPermissionsAndStart()
            } else {
                tvStatus.text = "Без разрешения 'Поверх окон' не будет работать в фоне!"
            }
        }
    }
}
