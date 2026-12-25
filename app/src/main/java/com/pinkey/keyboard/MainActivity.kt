package com.pinkey.keyboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var autoSendBtn: Button? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "মাইক্রোফোন অনুমতি চালু হয়েছে!" else "ভয়েস টাইপিংয়ের জন্য মাইক অনুমতি প্রয়োজন।",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateAutoSendButtonLabel() {
        val enabled = PinKeyAccessibilityService.isEnabled()
        autoSendBtn?.text = if (enabled) {
            "৪. অটো-সেন্ড চালু আছে ✓ (WhatsApp চ্যাটে ১ ক্লিক)"
        } else {
            "৪. অটো-সেন্ড চালু করুন (১ ক্লিকে সরাসরি চ্যাটে)"
        }
    }

    override fun onResume() {
        super.onResume()
        updateAutoSendButtonLabel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 110, 56, 56)
        }

        val title = TextView(this).apply {
            text = "PinKey ডিফল্ট কিবোর্ড (v1.6)"
            textSize = 23f
            setPadding(0, 0, 0, 18)
        }

        val desc = TextView(this).apply {
            text = "কোনো লগইন বা Google Sign-In লাগবে না — অফলাইনে সরাসরি চালু হবে!\n\n" +
                "১. 'কিবোর্ড চালু করুন' বাটনে চাপ দিয়ে PinKey অন করুন।\n" +
                "২. 'ডিফল্ট কিবোর্ড সিলেক্ট করুন' চাপ দিয়ে PinKey বেছে নিন।\n" +
                "৩. ভয়েস টাইপিং ও রেকর্ডিংয়ের জন্য মাইক্রোফোন অনুমতি দিন।\n" +
                "৪. পিন করা ভয়েস, প্রোডাক্ট ও ছবি সরাসরি খোলা চ্যাটে অটো-সেন্ড করতে Accessibility অনুমতি চালু করুন (তাহলে আর WhatsApp বাছাই করার পপআপ আসবে না)।"
            textSize = 14.5f
            setPadding(0, 0, 0, 32)
        }

        val enableBtn = Button(this).apply {
            text = "১. কিবোর্ড চালু করুন (Enable)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        }

        val pickBtn = Button(this).apply {
            text = "২. ডিফল্ট কিবোর্ড সিলেক্ট করুন"
            setOnClickListener {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }

        val micBtn = Button(this).apply {
            text = "৩. মাইক্রোফোন অনুমতি দিন"
            setOnClickListener {
                val hasMic = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    Toast.makeText(this@MainActivity, "মাইক্রোফোন আগে থেকেই চালু আছে!", Toast.LENGTH_SHORT).show()
                } else {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        val accessibilityBtn = Button(this).apply {
            setOnClickListener {
                Toast.makeText(
                    this@MainActivity,
                    "তালিকা থেকে 'PinKey অটো-সেন্ড' খুঁজে অন করে দিন।",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        autoSendBtn = accessibilityBtn
        updateAutoSendButtonLabel()

        root.addView(title)
        root.addView(desc)
        root.addView(enableBtn)
        root.addView(pickBtn)
        root.addView(micBtn)
        root.addView(accessibilityBtn)
        setContentView(root)
    }
}
