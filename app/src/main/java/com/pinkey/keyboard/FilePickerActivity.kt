package com.pinkey.keyboard

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback

/**
 * Transparent helper Activity that handles <input type="file"> requests from PinKeyService
 * (because InputMethodService cannot call startActivityForResult directly).
 * Extends plain Activity so Theme.Translucent.NoTitleBar never crashes on Android 7–15.
 */
class FilePickerActivity : Activity() {

    companion object {
        private const val REQ_PICK_FILE = 4102
        private const val EXTRA_MIME = "extra_mime"
        private const val EXTRA_MULTIPLE = "extra_multiple"
        private var pendingCallback: ValueCallback<Array<Uri>>? = null

        fun launch(
            context: Context,
            callback: ValueCallback<Array<Uri>>,
            mimeType: String,
            allowMultiple: Boolean
        ) {
            pendingCallback?.onReceiveValue(null)
            pendingCallback = callback

            val intent = Intent(context, FilePickerActivity::class.java).apply {
                putExtra(EXTRA_MIME, mimeType.ifBlank { "*/*" })
                putExtra(EXTRA_MULTIPLE, allowMultiple)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mime = intent.getStringExtra(EXTRA_MIME) ?: "*/*"
        val allowMultiple = intent.getBooleanExtra(EXTRA_MULTIPLE, false)

        val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            if (allowMultiple) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(contentIntent, "ফাইল নির্বাচন করুন"), REQ_PICK_FILE)
        } catch (_: Exception) {
            pendingCallback?.onReceiveValue(null)
            pendingCallback = null
            delivered = true
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILE) return

        val cb = pendingCallback
        pendingCallback = null
        delivered = true

        if (resultCode == RESULT_OK && data != null) {
            val uris = mutableListOf<Uri>()
            val clip: ClipData? = data.clipData
            if (clip != null && clip.itemCount > 0) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
            cb?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        } else {
            cb?.onReceiveValue(null)
        }
        finish()
    }

    override fun onDestroy() {
        if (!delivered) {
            pendingCallback?.onReceiveValue(null)
            pendingCallback = null
        }
        super.onDestroy()
    }
}
