package vn.scoreisland

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        val key = EditText(this).apply {
            hint = "API key (football-data.org)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("key", ""))
        }
        val team = EditText(this).apply {
            hint = "ID đội (Barcelona = 81)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getString("team", "81"))
        }
        val info = TextView(this).apply {
            text = "Tỉ số hiện trên thông báo Live Updates (Android 16+). " +
                "Máy cũ hơn sẽ hiện thông báo thường trú."
        }
        val start = Button(this).apply { text = "Bắt đầu theo dõi" }
        val stop = Button(this).apply { text = "Dừng" }

        start.setOnClickListener {
            prefs.edit()
                .putString("key", key.text.toString().trim())
                .putString("team", team.text.toString().trim().ifEmpty { "81" })
                .apply()
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            startForegroundService(Intent(this, ScoreService::class.java))
        }
        stop.setOnClickListener { stopService(Intent(this, ScoreService::class.java)) }

        listOf(key, team, start, stop, info).forEach { root.addView(it) }
        setContentView(root)
    }
}
