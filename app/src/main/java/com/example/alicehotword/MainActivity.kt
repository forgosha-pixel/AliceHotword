package com.example.alicehotword

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var etKeyword: EditText
    private lateinit var etPackage: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvCommandsCount: TextView
    private lateinit var cardStatus: MaterialCardView
    private lateinit var viewStatusDot: android.view.View
    private lateinit var commandsContainer: LinearLayout

    private val REQ_MIC = 101
    private val REQ_OVERLAY = 102
    private val REQ_NOTIF = 103

    private val commands = mutableListOf<Pair<String, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etKeyword = findViewById(R.id.etKeyword)
        etPackage = findViewById(R.id.etPackage)
        tvStatus = findViewById(R.id.tvStatus)
        tvCommandsCount = findViewById(R.id.tvCommandsCount)
        cardStatus = findViewById(R.id.cardStatus)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        commandsContainer = findViewById(R.id.commandsContainer)

        loadCommands()
        renderCommands()
        setStatus("Не запущено", StatusState.IDLE)

        findViewById<MaterialButton>(R.id.btnSelectApp).setOnClickListener {
            showAppSelectionDialog()
        }
        findViewById<MaterialButton>(R.id.btnAddCommand).setOnClickListener {
            addCommand()
        }
        findViewById<MaterialButton>(R.id.btnStart).setOnClickListener {
            saveCommands()
            checkPermissionsAndStart()
        }
        findViewById<MaterialButton>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, HotwordService::class.java))
            setStatus("Остановлено", StatusState.IDLE)
        }

        ensureMicPermission()
    }

    private enum class StatusState { IDLE, WORKING, ACTIVE, ERROR }

    private fun setStatus(text: String, state: StatusState) {
        tvStatus.text = text
        val bgColor = when (state) {
            StatusState.WORKING -> ContextCompat.getColor(this, R.color.status_working_bg)
            StatusState.ACTIVE -> ContextCompat.getColor(this, R.color.status_active_bg)
            StatusState.ERROR -> ContextCompat.getColor(this, R.color.status_error_bg)
            StatusState.IDLE -> ContextCompat.getColor(this, R.color.status_idle_bg)
        }
        val dotColor = when (state) {
            StatusState.WORKING -> ContextCompat.getColor(this, R.color.accent_cyan)
            StatusState.ACTIVE -> ContextCompat.getColor(this, R.color.accent_green)
            StatusState.ERROR -> ContextCompat.getColor(this, R.color.accent_red)
            StatusState.IDLE -> ContextCompat.getColor(this, R.color.text_secondary)
        }
        cardStatus.setCardBackgroundColor(bgColor)
        viewStatusDot.setBackgroundColor(dotColor)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        } catch (_: Exception) {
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

    private fun getAppLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun renderCommands() {
        commandsContainer.removeAllViews()
        tvCommandsCount.text = commands.size.toString()

        if (commands.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Команд пока нет.\nДобавьте первую фразу выше."
                textSize = 15f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
            }
            commandsContainer.addView(tv)
            return
        }

        for ((index, cmd) in commands.withIndex()) {
            val phrase = cmd.first
            val pkg = cmd.second
            val appLabel = getAppLabel(pkg)

            val card = MaterialCardView(this).apply {
                radius = dp(12).toFloat()
                setCardBackgroundColor(ContextCompat.getColor(context, R.color.status_idle_bg))
                strokeColor = ContextCompat.getColor(context, R.color.bg_card_stroke)
                strokeWidth = dp(1)
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(8), dp(10))
            }

            val textsLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvPhrase = TextView(this).apply {
                text = "«$phrase»"
                textSize = 17f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }

            val tvApp = TextView(this).apply {
                text = "$appLabel  •  $pkg"
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            }

            textsLayout.addView(tvPhrase)
            textsLayout.addView(tvApp)

            val btnDel = MaterialButton(this).apply {
                text = "✕"
                textSize = 16f
                setTextColor(ContextCompat.getColor(context, R.color.accent_red))
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
                insetTop = 0
                insetBottom = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    commands.removeAt(index)
                    saveCommands()
                    renderCommands()
                }
            }

            row.addView(textsLayout)
            row.addView(btnDel)
            card.addView(row)
            commandsContainer.addView(card)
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
            Toast.makeText(this, "Команда обновлена", Toast.LENGTH_SHORT).show()
        } else {
            commands.add(phrase to pkg)
            Toast.makeText(this, "Команда добавлена", Toast.LENGTH_SHORT).show()
        }
        saveCommands()
        renderCommands()
        etKeyword.setText("")
        etPackage.setText("")
    }

    private fun showAppSelectionDialog() {
        val mainIntent = Intent(Intent.ACTION_MAIN, null)
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER)
        val resolvedInfos = packageManager.queryIntentActivities(mainIntent, 0)
        resolvedInfos.sortBy { it.loadLabel(packageManager).toString() }

        val appNames = mutableListOf<String>()
        val packageNames = mutableListOf<String>()

        for (info in resolvedInfos) {
            val appName = info.loadLabel(packageManager).toString()
            val pkgName = info.activityInfo.packageName
            if (pkgName != packageName) {
                appNames.add(appName)
                packageNames.add(pkgName)
            }
        }

        if (appNames.isEmpty()) {
            Toast.makeText(this, "Приложения не найдены", Toast.LENGTH_SHORT).show()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Выберите приложение")
            .setItems(appNames.toTypedArray()) { _, which ->
                etPackage.setText(packageNames[which])
                if (etKeyword.text.isNullOrEmpty()) {
                    etKeyword.setText(appNames[which].lowercase())
                }
                Toast.makeText(this, "Выбрано: ${appNames[which]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Нужно разрешение 'Поверх других приложений'", Toast.LENGTH_LONG).show()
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
        setStatus("Слушаю команды...", StatusState.ACTIVE)
        Toast.makeText(this, "Сервис запущен", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC || requestCode == REQ_NOTIF) {
            checkPermissionsAndStart()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                checkPermissionsAndStart()
            } else {
                setStatus("Нужно разрешение 'Поверх окон'", StatusState.ERROR)
            }
        }
    }
}
