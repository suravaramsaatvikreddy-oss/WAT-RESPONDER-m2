package com.saatvik.reply

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    private lateinit var log: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val power = Switch(this).apply {
            text = "Auto reply ON / OFF (v4)"
            textSize = 20f
            isChecked = prefs.getBoolean("on", false)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("on", on).apply() }
        }
        box.addView(power)
        fun button(label: String, action: () -> Unit) =
            box.addView(Button(this).apply { text = label; setOnClickListener { action() } })

        button("1. Allow notification access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        button("Keep running in background (turn off battery saving)") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

        val fields = mutableMapOf<String, EditText>()
        fun field(key: String, label: String, default: String = "") {
            box.addView(TextView(this).apply { text = label })
            val input = EditText(this).apply {
                setText(prefs.getString(key, default))
                if (key.endsWith("_key")) inputType = 129 // hidden like a password
            }
            fields[key] = input
            box.addView(input)
        }
        field("name", "Your name", "saatvik")
        field("mom", "Mom's chat name (exactly as in WhatsApp)", "Mom")
        field("dad", "Dad's chat name", "Dad")
        field("only", "Reply only to these names, comma separated (empty = all)")
        field("skip", "Never reply to these names, comma separated")
        field("extra", "Extra instructions (e.g. I am in college till 4 pm)")
        for (p in PROVIDERS) {
            field("${p.id}_key", "${p.label} API key")
            field("${p.id}_model", "${p.label} model", p.model)
        }
        button("2. Save") {
            val editor = prefs.edit()
            fields.forEach { (k, v) -> editor.putString(k, v.text.toString().trim()) }
            editor.apply()
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }
        button("Refresh log") { showLog() }
        log = TextView(this)
        box.addView(log)
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }

    private fun showLog() {
        log.text = getSharedPreferences("app", MODE_PRIVATE).getString("log", "No messages yet")
    }

    override fun onResume() {
        super.onResume()
        showLog()
    }
}
