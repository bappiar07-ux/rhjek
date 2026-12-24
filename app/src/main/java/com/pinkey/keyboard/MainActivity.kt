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

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "মাইক্রোফোন অনুমতি চালু হয়েছে!" else "ভয়েস টাইপিংয়ের জন্য মাইক অনুমতি প্রয়োজন।",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 120, 56, 56)
        }

        val title = TextView(this).apply {
            text = "PinKey ডিফল্ট কিবোর্ড (v1.2)"
            textSize = 23f
            setPadding(0, 0, 0, 20)
        }

        val desc = TextView(this).apply {
            text = "কোনো লগইন বা Google Sign-In লাগবে না — অফলাইনে সরাসরি চালু হবে!\n\n" +
                "১. প্রথমে 'কিবোর্ড চালু করুন' বাটনে চাপ দিয়ে PinKey অন করুন।\n" +
                "২. এরপর 'ডিফল্ট কিবোর্ড সিলেক্ট করুন' চাপ দিয়ে PinKey বেছে নিন।\n" +
                "৩. ভয়েস টাইপিং ও ভয়েস পিন রেকর্ডিংয়ের জন্য মাইক্রোফোন অনুমতি দিন।"
            textSize = 15f
            setPadding(0, 0, 0, 40)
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

        root.addView(title)
        root.addView(desc)
        root.addView(enableBtn)
        root.addView(pickBtn)
        root.addView(micBtn)
        setContentView(root)
    }
}
