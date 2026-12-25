package com.pinkey.keyboard

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.net.Uri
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
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Full native Android InputMethodService host for PinKey (v1.3 — Zero Login, Offline Bundled).
 * Loads PinKey directly from app/src/main/assets/www/ via https://appassets.androidplatform.net/
 * so WhatsApp, Messenger, TikTok, SMS, Email work IMMEDIATELY with:
 *  - NO Google Sign-In / NO login screen / NO account required
 *  - Instant offline startup straight from the APK
 *  - Direct InputConnection text commit, Bengali Unicode, emojis, backspace, cursor move, send
 *  - Direct image/sticker/product media insert via InputConnectionCompat.commitContent
 *  - Automatic ACTION_SEND share targeting the active app for voice notes (.wav/.m4a/.mp3)
 */
class PinKeyService : InputMethodService() {
    companion object {
        private const val LOCAL_HOST = "appassets.androidplatform.net"
        private const val LOCAL_URL = "https://$LOCAL_HOST/"
        private const val USE_OFFLINE_ASSETS = true
        private const val REMOTE_APP_URL = ""
        private const val DEFAULT_HEIGHT_DP = 336
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var containerView: FrameLayout? = null
    private var webView: WebView? = null
    private var currentEditorInfo: EditorInfo? = null

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "text/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") || lower.endsWith(".webmanifest") -> "application/json"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".ico") -> "image/x-icon"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".woff") -> "font/woff"
            lower.endsWith(".ttf") -> "font/ttf"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".wav") -> "audio/wav"
            else -> "application/octet-stream"
        }
    }

    private fun isTextMime(mime: String): Boolean {
        return mime.startsWith("text/") || mime == "application/json" || mime == "image/svg+xml"
    }

    private fun serveLocalAsset(rawPath: String?): WebResourceResponse {
        val cleaned = (rawPath ?: "")
            .substringBefore("?")
            .substringBefore("#")
            .trimStart('/')
        val candidate = if (cleaned.isEmpty() || cleaned.endsWith("/")) "index.html" else cleaned

        val headers = mapOf("Access-Control-Allow-Origin" to "*")

        // Return clean JSON error for /api/* in offline APK mode instead of index.html
        if (candidate.startsWith("api/")) {
            val jsonBytes = "{\"error\":\"অফলাইন মোডে এই AI ফিচারটি চালু নেই।\"}".toByteArray(Charsets.UTF_8)
            return WebResourceResponse(
                "application/json",
                "UTF-8",
                404,
                "Not Found",
                headers,
                ByteArrayInputStream(jsonBytes)
            )
        }

        if (candidate.contains("..")) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                403,
                "Forbidden",
                headers,
                ByteArrayInputStream(ByteArray(0))
            )
        }

        return try {
            val stream = assets.open("www/$candidate")
            val mime = guessMimeType(candidate)
            WebResourceResponse(
                mime,
                if (isTextMime(mime)) "UTF-8" else null,
                200,
                "OK",
                headers,
                stream
            )
        } catch (_: Exception) {
            val hasExt = candidate.substringAfterLast('/').contains('.')
            if (!hasExt) {
                try {
                    val indexStream = assets.open("www/index.html")
                    WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, indexStream)
                } catch (_: Exception) {
                    WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        404,
                        "Not Found",
                        headers,
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
            } else {
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    404,
                    "Not Found",
                    headers,
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateInputView(): View {
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CBE4EA"))
        }
        val heightPx = (resources.displayMetrics.density * DEFAULT_HEIGHT_DP).toInt()
        val startUrl = if (USE_OFFLINE_ASSETS || REMOTE_APP_URL.isBlank()) LOCAL_URL else REMOTE_APP_URL

        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                heightPx
            )
            setBackgroundColor(Color.parseColor("#CBE4EA"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (USE_OFFLINE_ASSETS && uri.scheme == "https" && uri.host == LOCAL_HOST) {
                        return serveLocalAsset(uri.path)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    // Keep the keyboard strictly inside PinKey; never redirect to Google Sign-In
                    if (USE_OFFLINE_ASSETS && uri.host != LOCAL_HOST) {
                        return true
                    }
                    if (!USE_OFFLINE_ASSETS && uri.host == "accounts.google.com") {
                        return true
                    }
                    return false
                }
            }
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

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null) return false
                    val acceptTypes = fileChooserParams?.acceptTypes ?: emptyArray()
                    val firstMime = acceptTypes.firstOrNull { !it.isNullOrBlank() } ?: "*/*"
                    val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    FilePickerActivity.launch(this@PinKeyService, filePathCallback, firstMime, allowMultiple)
                    return true
                }
            }
            addJavascriptInterface(PinKeyBridge(), "AndroidIME")
            loadUrl(startUrl)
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
