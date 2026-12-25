package com.pinkey.keyboard

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/**
 * Full native Android InputMethodService host for PinKey (v2.0 — OGG/Opus Voice + WhatsApp & Messenger Auto-Send).
 * Loads PinKey directly from app/src/main/assets/www/ via https://appassets.androidplatform.net/
 * so WhatsApp, WhatsApp Business, Dual WhatsApp Business, Messenger, Telegram work with:
 *  - NO Google Sign-In / NO login screen / NO account required
 *  - Instant offline startup straight from the APK
 *  - Direct InputConnection text commit, Bengali Unicode, emojis, backspace, cursor move, send
 *  - Direct image & product catalog in-chat preview via InputConnectionCompat.commitContent (auto-send if enabled)
 *  - Direct in-chat VOICE note auto-send supporting BOTH old Audio menu AND new WhatsApp Business Document -> Audio/Browse flow
 */
class PinKeyService : InputMethodService() {
    companion object {
        private const val LOCAL_HOST = "appassets.androidplatform.net"
        private const val LOCAL_URL = "https://$LOCAL_HOST/"
        private const val USE_OFFLINE_ASSETS = true
        private const val REMOTE_APP_URL = ""
        private const val DEFAULT_HEIGHT_DP = 356
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var containerView: FrameLayout? = null
    private var webView: WebView? = null
    private var currentEditorInfo: EditorInfo? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceKeepAlive = false
    private var currentVoiceLang = "bn-BD"
    private var voiceRestartRunnable: Runnable? = null
    private var lastRmsEmitMs = 0L

    private fun emitVoiceEvent(type: String, extras: Map<String, Any> = emptyMap()) {
        val obj = JSONObject()
        obj.put("type", type)
        for ((k, v) in extras) {
            obj.put(k, v)
        }
        val js = "window.__pkNativeVoiceEvent && window.__pkNativeVoiceEvent(" + obj.toString() + ");"
        mainHandler.post {
            webView?.evaluateJavascript(js, null)
        }
    }

    private fun destroySpeechRecognizerInternal() {
        voiceRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        voiceRestartRunnable = null
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
        speechRecognizer = null
    }

    private fun scheduleVoiceRestart(delayMs: Long) {
        if (!voiceKeepAlive) return
        voiceRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (voiceKeepAlive) {
                startListeningOnce(currentVoiceLang)
            }
        }
        voiceRestartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun startListeningOnce(langCode: String) {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            voiceKeepAlive = false
            emitVoiceEvent(
                "error",
                mapOf(
                    "code" to "no_permission",
                    "message" to "মাইক্রোফোন অনুমতি দিন (PinKey অ্যাপ খুলে ৩ নম্বর বাটন চাপুন)।"
                )
            )
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            voiceKeepAlive = false
            emitVoiceEvent(
                "error",
                mapOf(
                    "code" to "unavailable",
                    "message" to "ফোনে Google ভয়েস রিকগনিশন সেবা চালু নেই।"
                )
            )
            return
        }

        destroySpeechRecognizerInternal()
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (_: Exception) {
            voiceKeepAlive = false
            emitVoiceEvent(
                "error",
                mapOf(
                    "code" to "create_failed",
                    "message" to "ভয়েস ইঞ্জিন চালু করা যায়নি। আবার চেষ্টা করুন।"
                )
            )
            return
        }
        speechRecognizer = recognizer

        val normalizedLang = if (langCode == "en-US") "en-US" else "bn-BD"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, normalizedLang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, normalizedLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra("android.speech.extra.DICTATION_MODE", true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                emitVoiceEvent("ready")
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                val now = System.currentTimeMillis()
                if (now - lastRmsEmitMs >= 80L) {
                    lastRmsEmitMs = now
                    emitVoiceEvent("rms", mapOf("rms" to rmsdB.toDouble()))
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        currentInputConnection?.finishComposingText()
                        if (voiceKeepAlive) {
                            scheduleVoiceRestart(180L)
                        } else {
                            emitVoiceEvent("stopped")
                        }
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        if (voiceKeepAlive) {
                            scheduleVoiceRestart(420L)
                        } else {
                            currentInputConnection?.finishComposingText()
                            emitVoiceEvent(
                                "error",
                                mapOf("code" to "busy", "message" to "ভয়েস সেবা ব্যস্ত, আবার চেষ্টা করুন।")
                            )
                        }
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        voiceKeepAlive = false
                        currentInputConnection?.finishComposingText()
                        emitVoiceEvent(
                            "error",
                            mapOf(
                                "code" to "no_permission",
                                "message" to "মাইক্রোফোন অনুমতি দিন (PinKey অ্যাপ খুলে ৩ নম্বর বাটন চাপুন)।"
                            )
                        )
                    }
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        voiceKeepAlive = false
                        currentInputConnection?.finishComposingText()
                        emitVoiceEvent(
                            "error",
                            mapOf(
                                "code" to "lang_unavailable",
                                "message" to "বাংলা ভয়েস প্যাক ডাউনলোড করুন (Settings → Google → Voice → Offline speech recognition)।"
                            )
                        )
                    }
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER -> {
                        voiceKeepAlive = false
                        currentInputConnection?.finishComposingText()
                        emitVoiceEvent(
                            "error",
                            mapOf(
                                "code" to "network",
                                "message" to "ইন্টারনেট বা অফলাইন বাংলা ভয়েস প্যাক চালু করুন (Settings → Google → Voice)।"
                            )
                        )
                    }
                    else -> {
                        currentInputConnection?.finishComposingText()
                        if (voiceKeepAlive) {
                            scheduleVoiceRestart(300L)
                        } else {
                            emitVoiceEvent("stopped")
                        }
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = matches?.firstOrNull()?.trim().orEmpty()
                if (best.isNotEmpty()) {
                    currentInputConnection?.commitText("$best ", 1)
                    emitVoiceEvent("final", mapOf("text" to best))
                } else {
                    currentInputConnection?.finishComposingText()
                }
                if (voiceKeepAlive) {
                    scheduleVoiceRestart(140L)
                } else {
                    emitVoiceEvent("stopped")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partial = matches?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    currentInputConnection?.setComposingText(partial, 1)
                    emitVoiceEvent("partial", mapOf("text" to partial))
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            voiceKeepAlive = false
            emitVoiceEvent(
                "error",
                mapOf("code" to "start_failed", "message" to "ভয়েস রেকর্ডিং শুরু করা যায়নি।")
            )
        }
    }

    private fun stopNativeVoiceInternal() {
        voiceKeepAlive = false
        destroySpeechRecognizerInternal()
        currentInputConnection?.finishComposingText()
        emitVoiceEvent("stopped")
    }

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
            lower.endsWith(".ogg") || lower.endsWith(".opus") -> "audio/ogg"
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
        if (voiceKeepAlive || speechRecognizer != null) {
            stopNativeVoiceInternal()
        }
        currentEditorInfo = null
    }

    private fun normalizeMime(rawMime: String): String {
        val cleaned = rawMime.substringBefore(";").trim().lowercase()
        return when (cleaned) {
            "image/jpg" -> "image/jpeg"
            "audio/mp3" -> "audio/mpeg"
            "audio/opus", "application/ogg", "audio/x-ogg" -> "audio/ogg"
            "audio/x-wav" -> "audio/wav"
            "audio/m4a", "audio/x-m4a" -> "audio/mp4"
            else -> cleaned
        }
    }

    private fun isOggMagic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 'O'.code.toByte() &&
            bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() &&
            bytes[3] == 'S'.code.toByte()
    }

    private fun isKnownChatPackage(pkg: String): Boolean {
        return pkg == "com.whatsapp" ||
            pkg == "com.whatsapp.w4b" ||
            pkg == "com.facebook.orca" ||
            pkg == "org.telegram.messenger" ||
            pkg == "com.instagram.android" ||
            pkg == "com.viber.voip"
    }

    private fun saveAudioToMediaStore(bytes: ByteArray, rawMime: String, displayName: String): String? {
        return try {
            val resolver = contentResolver
            val titleStem = displayName.substringBeforeLast(".")
            val safeMime = normalizeMime(rawMime)
            val nowSec = System.currentTimeMillis() / 1000L

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cutoffSec = nowSec - 180L
                try {
                    resolver.delete(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?",
                        arrayOf("%PinKey%", "PK_%", cutoffSec.toString())
                    )
                } catch (_: Exception) {
                    // ignore cleanup failure
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.TITLE, titleStem)
                    put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
                    put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec)
                    put(MediaStore.Audio.Media.IS_MUSIC, 1)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/PinKey")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: return null

                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                }
                resolver.update(uri, doneValues, null, null)
                displayName
            } else {
                @Suppress("DEPRECATION")
                val musicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    "PinKey"
                )
                if (!musicDir.exists()) musicDir.mkdirs()
                val cutoffMs = System.currentTimeMillis() - 180_000L
                musicDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith("PK_") && f.lastModified() < cutoffMs) {
                        f.delete()
                    }
                }
                val outFile = File(musicDir, displayName)
                FileOutputStream(outFile).use { it.write(bytes) }
                MediaScannerConnection.scanFile(
                    this,
                    arrayOf(outFile.absolutePath),
                    arrayOf(safeMime),
                    null
                )
                displayName
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun shareFileViaIntent(
        fileUri: Uri,
        mimeType: String,
        caption: String,
        isAudio: Boolean
    ) {
        val cleanMime = normalizeMime(mimeType)
        val targetPackage = currentEditorInfo?.packageName
        val safeClip = ClipData.newRawUri("pinkey_media", fileUri)
        val capturedTitle = PinKeyAccessibilityService.instance?.readActiveChatTitle(targetPackage)
        if (!targetPackage.isNullOrBlank() && targetPackage != packageName && PinKeyAccessibilityService.isEnabled()) {
            PinKeyAccessibilityService.instance?.armIntentAutoSend(
                targetPackage = targetPackage,
                chatTitle = capturedTitle.orEmpty(),
                caption = caption,
                isAudio = isAudio
            )
        }

        if (!targetPackage.isNullOrBlank() && targetPackage != packageName) {
            try {
                grantUriPermission(targetPackage, fileUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
                // ignore if package denies explicit grant
            }
        }

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = cleanMime
            clipData = safeClip
            putExtra(Intent.EXTRA_STREAM, fileUri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank() && targetPackage != packageName) {
                setPackage(targetPackage)
                try {
                    val matches = packageManager.queryIntentActivities(this, 0)
                    val directMatch = matches.firstOrNull {
                        it.activityInfo?.packageName == targetPackage
                    }
                    if (matches.size == 1 && directMatch != null) {
                        component = ComponentName(
                            directMatch.activityInfo.packageName,
                            directMatch.activityInfo.name
                        )
                    }
                } catch (_: Exception) {
                    // keep setPackage fallback
                }
            }
        }
        try {
            startActivity(sendIntent)
        } catch (_: Exception) {
            val baseIntent = Intent(Intent.ACTION_SEND).apply {
                type = cleanMime
                clipData = safeClip
                putExtra(Intent.EXTRA_STREAM, fileUri)
                if (caption.isNotBlank()) putExtra(Intent.EXTRA_TEXT, caption)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(baseIntent, "পাঠান").apply {
                clipData = safeClip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(chooser)
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun tryCommitContent(
        contentUri: Uri,
        safeName: String,
        rawMime: String
    ): Boolean {
        val ic = currentInputConnection ?: return false
        val info = currentEditorInfo ?: return false
        val cleanMime = normalizeMime(rawMime)
        val targetPkg = info.packageName.orEmpty()
        val isImage = cleanMime.startsWith("image/")
        val supported = EditorInfoCompat.getContentMimeTypes(info)
        val acceptsMime = supported.any { pattern ->
            val p = pattern.lowercase()
            p == "*/*" ||
                p == cleanMime ||
                (p.endsWith("/*") && cleanMime.startsWith(p.removeSuffix("*")))
        }
        if (!acceptsMime && !(isImage && isKnownChatPackage(targetPkg))) {
            return false
        }
        if (targetPkg.isNotBlank() && targetPkg != packageName) {
            try {
                grantUriPermission(targetPkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
                // ignore and still attempt commitContent
            }
        }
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
        return try {
            InputConnectionCompat.commitContent(ic, info, inputContentInfo, flags, null)
        } catch (_: Exception) {
            false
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
        fun setComposingText(text: String) {
            mainHandler.post {
                currentInputConnection?.setComposingText(text, 1)
            }
        }

        @JavascriptInterface
        fun finishComposingText() {
            mainHandler.post {
                currentInputConnection?.finishComposingText()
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
                    val targetPkg = info?.packageName.orEmpty()
                    val cleanMime = normalizeMime(mimeType)
                    val isAudio = cleanMime.startsWith("audio/")
                    val isImage = cleanMime.startsWith("image/")
                    val isWhatsApp = targetPkg == "com.whatsapp" || targetPkg == "com.whatsapp.w4b"
                    val autoService = PinKeyAccessibilityService.instance

                    // 1. VOICE / AUDIO:
                    //    - Always try direct commitContent() first (works in Telegram & audio-capable apps).
                    //    - Inside WhatsApp / WhatsApp Business / Dual WhatsApp Business with Auto-Send ON:
                    //      save uniquely into Music/PinKey/PK_<stamp>_<stem>.<ext> via MediaStore, then
                    //      automate Attach -> (Audio OR new Document -> Browse/Search) -> PK_<stamp> -> Send
                    //      right INSIDE the active chat without leaving or showing "Complete action using"!
                    if (isAudio) {
                        if (bytes.isEmpty()) {
                            Toast.makeText(
                                this@PinKeyService,
                                "ভয়েস ফাইলটি খালি — মুছে ফেলে আবার রেকর্ড বা আপলোড করুন।",
                                Toast.LENGTH_LONG
                            ).show()
                            return@post
                        }
                        val isOggBytes = isOggMagic(bytes) ||
                            safeName.endsWith(".ogg", ignoreCase = true) ||
                            safeName.endsWith(".opus", ignoreCase = true)
                        val finalMime = if (isOggBytes) "audio/ogg" else cleanMime
                        val finalName = if (isOggBytes && !safeName.endsWith(".ogg", ignoreCase = true)) {
                            safeName.substringBeforeLast(".") + ".ogg"
                        } else {
                            safeName
                        }
                        // Same primary API as images/products: try native commitContent() first
                        if (tryCommitContent(contentUri, finalName, finalMime)) {
                            return@post
                        }
                        val isMessenger = targetPkg == "com.facebook.orca"
                        if (isWhatsApp) {
                            if (autoService != null && PinKeyAccessibilityService.isEnabled()) {
                                val ext = if (isOggBytes) "ogg" else safeName.substringAfterLast(".", "ogg").ifBlank { "ogg" }
                                val stamp = (System.currentTimeMillis() % 1_000_000L).toString().padStart(6, '0')
                                val stem = safeName.substringBeforeLast(".").replace(Regex("[^a-zA-Z0-9_-]"), "_").take(18).ifBlank { "voice" }
                                val searchToken = "PK_${stamp}"
                                val uniqueAudioName = "${searchToken}_${stem}.${ext}"
                                val savedName = saveAudioToMediaStore(bytes, finalMime, uniqueAudioName)
                                if (savedName != null) {
                                    // Wait briefly so MediaStore / documentsui finishes indexing the new .ogg row
                                    mainHandler.postDelayed({
                                        autoService.armVoiceInChatAutoSend(
                                            targetPackage = targetPkg,
                                            displayName = savedName,
                                            searchToken = searchToken
                                        )
                                        requestHideSelf(0)
                                    }, 220L)
                                    return@post
                                } else {
                                    Toast.makeText(
                                        this@PinKeyService,
                                        "অডিও ফাইল সেভ করা যায়নি — শেয়ার মেনু খোলা হচ্ছে।",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            } else {
                                Toast.makeText(
                                    this@PinKeyService,
                                    "সরাসরি চ্যাটে ভয়েস পাঠাতে PinKey অ্যাপে ৪ নম্বর অনুমতি চালু করুন।",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        } else if (isMessenger && (autoService == null || !PinKeyAccessibilityService.isEnabled())) {
                            Toast.makeText(
                                this@PinKeyService,
                                "Messenger-এ অটো-সেন্ড করতে PinKey অ্যাপে ৪ নম্বর অনুমতি চালু করুন।",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        shareFileViaIntent(contentUri, finalMime, caption, true)
                        return@post
                    }

                    // 2. IMAGE & PRODUCT CATALOG (image + caption):
                    //    Always insert straight into the open chat via InputConnectionCompat.commitContent()
                    //    so WhatsApp / Messenger / Telegram open their native in-chat preview.
                    //    When Auto-Send is ON, also tap Send automatically after verifying caption!
                    if (isImage) {
                        if (autoService != null && PinKeyAccessibilityService.isEnabled() && targetPkg.isNotBlank()) {
                            autoService.armDirectPreviewAutoSend(targetPkg, caption)
                        }
                        if (caption.isNotBlank()) {
                            try {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("pinkey_caption", caption))
                            } catch (_: Exception) {
                                // ignore clipboard backup failure
                            }
                            if (ic != null) {
                                ic.commitText(caption, 1)
                                mainHandler.postDelayed({
                                    val committed = tryCommitContent(contentUri, safeName, cleanMime)
                                    if (!committed) {
                                        shareFileViaIntent(contentUri, cleanMime, caption, false)
                                    }
                                }, 140L)
                            } else {
                                if (!tryCommitContent(contentUri, safeName, cleanMime)) {
                                    shareFileViaIntent(contentUri, cleanMime, caption, false)
                                }
                            }
                        } else {
                            val committed = tryCommitContent(contentUri, safeName, cleanMime)
                            if (!committed) {
                                shareFileViaIntent(contentUri, cleanMime, "", false)
                            }
                        }
                        return@post
                    }

                    // 3. Any other media type
                    if (!tryCommitContent(contentUri, safeName, cleanMime)) {
                        shareFileViaIntent(contentUri, cleanMime, caption, false)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun hasAutoSendAccess(): Boolean {
            return PinKeyAccessibilityService.isEnabled()
        }

        @JavascriptInterface
        fun openAutoSendSettings() {
            mainHandler.post {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    // ignore
                }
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
                val metrics = resources.displayMetrics
                val maxScreenPx = (metrics.heightPixels * 0.66f).toInt().coerceAtLeast(320)
                val requestedPx = (metrics.density * heightDp.coerceIn(260, 560)).toInt()
                val finalPx = requestedPx.coerceAtMost(maxScreenPx)
                webView?.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    finalPx
                )
                webView?.requestLayout()
            }
        }

        @JavascriptInterface
        fun startNativeVoice(langCode: String): Boolean {
            mainHandler.post {
                currentVoiceLang = if (langCode == "en-US") "en-US" else "bn-BD"
                voiceKeepAlive = true
                startListeningOnce(currentVoiceLang)
            }
            return true
        }

        @JavascriptInterface
        fun stopNativeVoice() {
            mainHandler.post {
                stopNativeVoiceInternal()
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
        voiceKeepAlive = false
        destroySpeechRecognizerInternal()
        webView?.destroy()
        webView = null
        containerView = null
        super.onDestroy()
    }
}
