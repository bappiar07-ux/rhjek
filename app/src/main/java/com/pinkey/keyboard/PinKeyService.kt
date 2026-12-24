package com.pinkey.keyboard

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import java.io.File
import java.io.FileOutputStream

/**
 * Full native Android InputMethodService host for PinKey.
 * Works just like Gboard inside WhatsApp, Messenger, TikTok, SMS, Email, etc.:
 *  - Direct text commit, Bengali Unicode, emojis, backspace, cursor move, enter/send
 *  - Direct image/sticker/product media insert via InputConnectionCompat.commitContent
 *  - Automatic ACTION_SEND share targeting the active app for voice notes (.wav/.m4a/.mp3)
 *  - Microphone permission passthrough for voice typing inside the keyboard
 */
class PinKeyService : InputMethodService() {
    companion object {
        // Pre-filled with your current PinKey HTTPS URL. Change this if you deploy to a custom domain.
        private const val APP_URL = "https://ais-dev-jwu7rsrmsmegyfb5mvs3t2-703661999414.asia-southeast1.run.app"
        private const val DEFAULT_HEIGHT_DP = 360
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var containerView: FrameLayout? = null
    private var webView: WebView? = null
    private var currentEditorInfo: EditorInfo? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateInputView(): View {
        val container = FrameLayout(this)
        val heightPx = (resources.displayMetrics.density * DEFAULT_HEIGHT_DP).toInt()
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                heightPx
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val hasMic = ContextCompat.checkSelfPermission(
                        this@PinKeyService,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    val wantAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (wantAudio && hasMic) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        request.deny()
                    }
                }
            }
            addJavascriptInterface(PinKeyBridge(), "AndroidIME")
            loadUrl(APP_URL)
        }
        containerView = container
        webView = wv
        container.addView(wv)
        return container
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentEditorInfo = info
        webView?.onResume()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        currentEditorInfo = null
    }

    private fun shareFileViaIntent(fileUri: android.net.Uri, mimeType: String, caption: String) {
        val targetPackage = currentEditorInfo?.packageName
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, fileUri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank() && targetPackage != packageName) {
                setPackage(targetPackage)
            }
        }
        try {
            startActivity(sendIntent)
        } catch (_: Exception) {
            // Host app rejected direct package share — open generic chooser (WhatsApp/Messenger/TikTok)
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, fileUri)
                    if (caption.isNotBlank()) putExtra(Intent.EXTRA_TEXT, caption)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "পাঠান"
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(chooser)
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    inner class PinKeyBridge {
        @JavascriptInterface
        fun commitText(text: String) {
            mainHandler.post {
                currentInputConnection?.commitText(text, 1)
            }
        }

        @JavascriptInterface
        fun deleteBackward() {
            mainHandler.post {
                val ic = currentInputConnection ?: return@post
                val selected = ic.getSelectedText(0)
                if (!selected.isNullOrEmpty()) {
                    ic.commitText("", 1)
                } else {
                    ic.deleteSurroundingText(1, 0)
                }
            }
        }

        @JavascriptInterface
        fun deleteChars(count: Int) {
            mainHandler.post {
                val safe = count.coerceIn(1, 64)
                currentInputConnection?.deleteSurroundingText(safe, 0)
            }
        }

        @JavascriptInterface
        fun sendEnter() {
            mainHandler.post {
                val ic = currentInputConnection ?: return@post
                val action = (currentEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                when (action) {
                    EditorInfo.IME_ACTION_SEND,
                    EditorInfo.IME_ACTION_SEARCH,
                    EditorInfo.IME_ACTION_GO,
                    EditorInfo.IME_ACTION_DONE -> {
                        ic.performEditorAction(action)
                    }
                    else -> {
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    }
                }
            }
        }

        @JavascriptInterface
        fun moveCursor(delta: Int) {
            mainHandler.post {
                val ic = currentInputConnection ?: return@post
                val extracted = ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
                if (extracted != null) {
                    val newPos = (extracted.selectionStart + delta).coerceIn(0, extracted.text?.length ?: 0)
                    ic.setSelection(newPos, newPos)
                } else {
                    val key = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                    val steps = kotlin.math.abs(delta).coerceAtMost(20)
                    repeat(steps) {
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                    }
                }
            }
        }

        @JavascriptInterface
        fun commitMedia(base64Data: String, mimeType: String, filename: String, caption: String): Boolean {
            return try {
                val cleanBase64 = if (base64Data.contains(",")) {
                    base64Data.substringAfter(",")
                } else {
                    base64Data
                }
                val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
                val dir = File(cacheDir, "shared_media")
                if (!dir.exists()) dir.mkdirs()

                // Keep cache folder small by cleaning old temporary media
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }

                val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "pinkey_media" }
                val outFile = File(dir, safeName)
                FileOutputStream(outFile).use { it.write(bytes) }

                val authority = "$packageName.fileprovider"
                val contentUri = FileProvider.getUriForFile(this@PinKeyService, authority, outFile)

                mainHandler.post {
                    val ic = currentInputConnection
                    val info = currentEditorInfo
                    val cleanMime = mimeType.substringBefore(";").trim().lowercase()

                    // Try Gboard-style direct commitContent first (works for images/stickers/GIFs in WhatsApp/Messenger)
                    var committed = false
                    if (ic != null && info != null) {
                        val supported = EditorInfoCompat.getContentMimeTypes(info)
                        val acceptsMime = supported.any { pattern ->
                            pattern == "*/*" ||
                                pattern.equals(cleanMime, ignoreCase = true) ||
                                (pattern.endsWith("/*") && cleanMime.startsWith(pattern.removeSuffix("*")))
                        }
                        if (acceptsMime) {
                            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
                            } else {
                                0
                            }
                            val inputContentInfo = InputContentInfoCompat(
                                contentUri,
                                ClipDescription(safeName, arrayOf(cleanMime)),
                                null
                            )
                            committed = InputConnectionCompat.commitContent(ic, info, inputContentInfo, flags, null)
                            if (committed && caption.isNotBlank()) {
                                ic.commitText(caption, 1)
                            }
                        }
                    }

                    // If the active app doesn't accept direct commitContent (e.g., audio voice notes),
                    // open direct ACTION_SEND targeted at that exact app (WhatsApp / Messenger / TikTok)!
                    if (!committed) {
                        shareFileViaIntent(contentUri, cleanMime, caption)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            mainHandler.post {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(intent, "পাঠান").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(chooser)
                } catch (_: Exception) {
                    // ignore
                }
            }
        }

        @JavascriptInterface
        fun switchKeyboard() {
            mainHandler.post {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }

        @JavascriptInterface
        fun resizeKeyboard(heightDp: Int) {
            mainHandler.post {
                val clamped = heightDp.coerceIn(240, 520)
                val px = (resources.displayMetrics.density * clamped).toInt()
                webView?.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    px
                )
                webView?.requestLayout()
            }
        }

        @JavascriptInterface
        fun openSettings() {
            mainHandler.post {
                val intent = Intent(this@PinKeyService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        }
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        containerView = null
        super.onDestroy()
    }
}
