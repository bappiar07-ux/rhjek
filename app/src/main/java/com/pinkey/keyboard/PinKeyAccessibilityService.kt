package com.pinkey.keyboard

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Accessibility helper (v2.0) that sends pinned OGG VOICE, PRODUCT, and IMAGE straight inside
 * the currently open WhatsApp / WhatsApp Business / Dual WhatsApp Business chat with 1 click:
 *  - Voice notes (.ogg / Opus): supports BOTH the classic Attach -> Audio menu AND the redesigned 2025/2026
 *    WhatsApp Business Attach -> Document -> Browse documents / Audio filter -> Search PK_* -> Send!
 *  - Images & Product Catalog: after commitContent() opens the in-chat preview, verifies
 *    the caption and automatically taps Send.
 *  - Intent fallback: resolves Dual-App chooser and contact picker if ACTION_SEND is used.
 */
class PinKeyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PinKeyAccessibilityService? = null

        fun isEnabled(): Boolean = instance != null
    }

    private enum class Mode {
        VOICE_IN_CHAT,
        DIRECT_PREVIEW,
        INTENT_FALLBACK
    }

    private enum class AudioStep {
        TAP_ATTACH,
        TAP_AUDIO_OR_DOCUMENT,
        PICK_AUDIO,
        CONFIRM_SEND
    }

    private data class AutoSendTask(
        val mode: Mode,
        val targetPackage: String,
        val createdAtMs: Long,
        val timeoutMs: Long,
        val displayName: String = "",
        val searchToken: String = "",
        val chatTitle: String = "",
        val caption: String = "",
        val isAudio: Boolean = false,
        var audioStep: AudioStep = AudioStep.TAP_ATTACH,
        var browseTapped: Boolean = false,
        var audioFilterTapped: Boolean = false,
        var searchTapped: Boolean = false,
        var searchTyped: Boolean = false,
        var contactTapped: Boolean = false,
        var captionApplied: Boolean = false,
        var confirmTaps: Int = 0,
        var attempts: Int = 0
    )

    private val handler = Handler(Looper.getMainLooper())
    private var activeTask: AutoSendTask? = null
    private var lastActionMs = 0L
    private var retryRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        clearTask()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearTask()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        // keep alive
    }

    fun readActiveChatTitle(targetPackage: String?): String? {
        if (targetPackage.isNullOrBlank()) return null
        val root = getRootForPackage(targetPackage) ?: return null
        val ids = listOf(
            "${targetPackage}:id/conversation_contact_name",
            "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp.w4b:id/conversation_contact_name",
            "com.facebook.orca:id/thread_title",
            "com.facebook.orca:id/title",
            "${targetPackage}:id/toolbar_title",
            "android:id/action_bar_title"
        )
        for (id in ids) {
            try {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                val txt = nodes?.firstOrNull()?.text?.toString()?.trim()
                if (!txt.isNullOrBlank()) return txt
            } catch (_: Exception) {
                // ignore
            }
        }
        return null
    }

    fun armVoiceInChatAutoSend(
        targetPackage: String,
        displayName: String,
        searchToken: String
    ) {
        clearTask()
        activeTask = AutoSendTask(
            mode = Mode.VOICE_IN_CHAT,
            targetPackage = targetPackage,
            createdAtMs = System.currentTimeMillis(),
            timeoutMs = 22_000L,
            displayName = displayName,
            searchToken = searchToken,
            audioStep = AudioStep.TAP_ATTACH
        )
        scheduleTick(220L)
    }

    fun armDirectPreviewAutoSend(targetPackage: String, caption: String) {
        clearTask()
        activeTask = AutoSendTask(
            mode = Mode.DIRECT_PREVIEW,
            targetPackage = targetPackage,
            createdAtMs = System.currentTimeMillis(),
            timeoutMs = 9_000L,
            caption = caption
        )
        scheduleTick(260L)
    }

    fun armIntentAutoSend(
        targetPackage: String,
        chatTitle: String,
        caption: String,
        isAudio: Boolean
    ) {
        clearTask()
        activeTask = AutoSendTask(
            mode = Mode.INTENT_FALLBACK,
            targetPackage = targetPackage,
            createdAtMs = System.currentTimeMillis(),
            timeoutMs = 14_000L,
            chatTitle = chatTitle,
            caption = caption,
            isAudio = isAudio
        )
        scheduleTick(320L)
    }

    private fun clearTask() {
        retryRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable = null
        activeTask = null
    }

    private fun scheduleTick(delayMs: Long) {
        retryRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { processActiveTask() }
        retryRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun notify(msg: String) {
        handler.post {
            try {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                // ignore toast error
            }
        }
    }

    private fun notifyTimeout(task: AutoSendTask) {
        if (task.mode != Mode.VOICE_IN_CHAT) return
        val msg = when (task.audioStep) {
            AudioStep.TAP_ATTACH -> "ভয়েস সেন্ড থেমেছে: Attach আইকন খুঁজে পাওয়া যায়নি।"
            AudioStep.TAP_AUDIO_OR_DOCUMENT -> "ভয়েস সেন্ড থেমেছে: Audio বা Document অপশন মেলেনি।"
            AudioStep.PICK_AUDIO -> "ভয়েস সেন্ড থেমেছে: তালিকায় ${task.searchToken}.ogg পাওয়া যায়নি।"
            AudioStep.CONFIRM_SEND -> "ভয়েস সেন্ড থেমেছে: Send বাটন খুঁজে পাওয়া যায়নি।"
        }
        notify(msg)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val task = activeTask ?: return
        if (System.currentTimeMillis() - task.createdAtMs > task.timeoutMs) {
            notifyTimeout(task)
            clearTask()
            return
        }
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        scheduleTick(130L)
    }

    private fun isFilePickerPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("documentsui") ||
            p.contains("filemanager") ||
            p.contains("filepicker") ||
            p.contains("media.module") ||
            p.contains("nbu.files") ||
            p.contains("com.vivo.file") ||
            p.contains("com.bbk.file")
    }

    private fun getRootForPackage(targetPackage: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() == targetPackage) {
            return active
        }
        try {
            val allWindows = windows
            for (win in allWindows) {
                val r = win.root ?: continue
                if (r.packageName?.toString() == targetPackage) {
                    return r
                }
            }
        } catch (_: Exception) {
            // fallback
        }
        return active
    }

    private fun getActiveOrPickerRoot(targetPackage: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && (activePkg == targetPackage || isFilePickerPackage(activePkg))) {
            return active
        }
        return getRootForPackage(targetPackage)
    }

    private fun canAct(): Boolean {
        return (System.currentTimeMillis() - lastActionMs) >= 260L
    }

    private fun markActed() {
        lastActionMs = System.currentTimeMillis()
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 6) {
            try {
                if (cur.isClickable && cur.isEnabled) {
                    val ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (ok) {
                        markActed()
                        return true
                    }
                }
                cur = cur.parent
            } catch (_: Exception) {
                return false
            }
            depth++
        }
        return false
    }

    private fun tryScrollForward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        try {
            if (node.isVisibleToUser && node.isScrollable) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                    markActed()
                    return true
                }
            }
            for (i in 0 until node.childCount) {
                if (tryScrollForward(node.getChild(i))) return true
            }
        } catch (_: Exception) {
            // ignore stale node
        }
        return false
    }

    private fun findByViewIds(root: AccessibilityNodeInfo, ids: List<String>): AccessibilityNodeInfo? {
        for (id in ids) {
            try {
                val list = root.findAccessibilityNodeInfosByViewId(id)
                val match = list?.firstOrNull { it.isVisibleToUser }
                if (match != null) return match
            } catch (_: Exception) {
                // ignore
            }
        }
        return null
    }

    private fun findNodeByPredicate(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        try {
            if (node.isVisibleToUser && predicate(node)) {
                return node
            }
            for (i in 0 until node.childCount) {
                val found = findNodeByPredicate(node.getChild(i), predicate)
                if (found != null) return found
            }
        } catch (_: Exception) {
            return null
        }
        return null
    }

    private fun setCaptionText(root: AccessibilityNodeInfo, targetPkg: String, caption: String): Boolean {
        if (caption.isBlank()) return false
        val captionNode = findByViewIds(
            root,
            listOf(
                "${targetPkg}:id/caption",
                "com.whatsapp:id/caption",
                "com.whatsapp.w4b:id/caption"
            )
        ) ?: return false

        val existing = captionNode.text?.toString()?.trim().orEmpty()
        if (existing.contains(caption.take(12).trim())) {
            return true
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, caption)
        }
        if (captionNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            markActed()
            return true
        }
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("pinkey_caption", caption))
            captionNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val pasted = captionNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (pasted) markActed()
            pasted
        } catch (_: Exception) {
            false
        }
    }

    private fun findSendButton(root: AccessibilityNodeInfo, targetPkg: String): AccessibilityNodeInfo? {
        val byId = findByViewIds(
            root,
            listOf(
                "${targetPkg}:id/send",
                "com.whatsapp:id/send",
                "com.whatsapp.w4b:id/send",
                "org.telegram.messenger:id/send"
            )
        )
        if (byId != null) return byId

        return findNodeByPredicate(root) { n ->
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
            val isSendLabel = desc == "send" ||
                desc == "পাঠান" ||
                desc == "send audio" ||
                desc.startsWith("send ") ||
                txt == "send" ||
                txt == "পাঠান"
            isSendLabel && (n.isClickable || n.parent?.isClickable == true)
        }
    }

    private fun isAttachSheetVisible(root: AccessibilityNodeInfo): Boolean {
        val hasGallery = findNodeByPredicate(root) { n ->
            val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
            t == "gallery" || t == "গ্যালারি"
        } != null
        val hasDocOrAudio = findNodeByPredicate(root) { n ->
            val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
            t == "document" || t == "ডকুমেন্ট" || t == "audio" || t == "অডিও"
        } != null
        return hasGallery && hasDocOrAudio
    }

    private fun processActiveTask() {
        val task = activeTask ?: return
        if (System.currentTimeMillis() - task.createdAtMs > task.timeoutMs) {
            notifyTimeout(task)
            clearTask()
            return
        }
        if (!canAct()) {
            scheduleTick(180L)
            return
        }

        when (task.mode) {
            Mode.DIRECT_PREVIEW -> handleDirectPreview(task)
            Mode.VOICE_IN_CHAT -> handleVoiceInChat(task)
            Mode.INTENT_FALLBACK -> handleIntentFallback(task)
        }
    }

    private fun handleDirectPreview(task: AutoSendTask) {
        val root = getRootForPackage(task.targetPackage)
        if (root == null || root.packageName?.toString() != task.targetPackage) {
            scheduleTick(220L)
            return
        }

        val hasPreviewCaption = findByViewIds(
            root,
            listOf(
                "${task.targetPackage}:id/caption",
                "com.whatsapp:id/caption",
                "com.whatsapp.w4b:id/caption"
            )
        ) != null

        if (hasPreviewCaption && task.caption.isNotBlank() && !task.captionApplied) {
            setCaptionText(root, task.targetPackage, task.caption)
            task.captionApplied = true
            scheduleTick(240L)
            return
        }

        if (hasPreviewCaption || task.attempts >= 2) {
            val sendBtn = findSendButton(root, task.targetPackage)
            if (sendBtn != null && clickNodeOrParent(sendBtn)) {
                clearTask()
                return
            }
        }

        task.attempts++
        scheduleTick(260L)
    }

    private fun handleVoiceInChat(task: AutoSendTask) {
        val root = getActiveOrPickerRoot(task.targetPackage)
        if (root == null) {
            scheduleTick(240L)
            return
        }
        val currentPkg = root.packageName?.toString().orEmpty()

        when (task.audioStep) {
            AudioStep.TAP_ATTACH -> {
                if (isAttachSheetVisible(root)) {
                    task.audioStep = AudioStep.TAP_AUDIO_OR_DOCUMENT
                    task.attempts = 0
                    scheduleTick(180L)
                    return
                }
                val attach = findByViewIds(
                    root,
                    listOf(
                        "${task.targetPackage}:id/input_attach_button",
                        "com.whatsapp:id/input_attach_button",
                        "com.whatsapp.w4b:id/input_attach_button"
                    )
                ) ?: findNodeByPredicate(root) { n ->
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    desc == "attach" || desc.contains("সংযুক্ত")
                }
                if (attach != null && clickNodeOrParent(attach)) {
                    task.audioStep = AudioStep.TAP_AUDIO_OR_DOCUMENT
                    task.attempts = 0
                    scheduleTick(360L)
                } else {
                    task.attempts++
                    scheduleTick(260L)
                }
            }

            AudioStep.TAP_AUDIO_OR_DOCUMENT -> {
                // 1st priority: Classic WhatsApp standalone "Audio" tile
                val audioItem = findNodeByPredicate(root) { n ->
                    val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    txt == "audio" || txt == "অডিও" || desc == "audio" || desc == "অডিও"
                }
                if (audioItem != null && clickNodeOrParent(audioItem)) {
                    task.audioStep = AudioStep.PICK_AUDIO
                    task.attempts = 0
                    scheduleTick(520L)
                    return
                }

                // 2nd priority: Redesigned 2025/2026 WhatsApp Business "Document" tile (includes Audio!)
                val docItem = findNodeByPredicate(root) { n ->
                    val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    val id = n.viewIdResourceName?.lowercase().orEmpty()
                    txt == "document" ||
                        txt == "ডকুমেন্ট" ||
                        desc == "document" ||
                        desc == "ডকুমেন্ট" ||
                        id.contains("pickfiletype_document")
                }
                if (docItem != null && clickNodeOrParent(docItem)) {
                    task.audioStep = AudioStep.PICK_AUDIO
                    task.attempts = 0
                    scheduleTick(600L)
                    return
                }

                // Try scrolling the Attach sheet in case items sit below the fold
                if (task.attempts >= 2 && tryScrollForward(root)) {
                    scheduleTick(340L)
                    return
                }

                task.attempts++
                scheduleTick(280L)
            }

            AudioStep.PICK_AUDIO -> {
                val token = task.searchToken
                // A. Check if the exact PK_* file is already visible in list (skip EditText/search box!)
                val fileMatch = findNodeByPredicate(root) { n ->
                    val cls = n.className?.toString().orEmpty()
                    val id = n.viewIdResourceName?.lowercase().orEmpty()
                    if (cls.contains("EditText") || id.contains("search_src_text")) {
                        return@findNodeByPredicate false
                    }
                    val txt = n.text?.toString().orEmpty()
                    val desc = n.contentDescription?.toString().orEmpty()
                    txt.contains(task.displayName, ignoreCase = true) ||
                        desc.contains(task.displayName, ignoreCase = true) ||
                        (token.length >= 6 && (txt.contains(token, ignoreCase = true) || desc.contains(token, ignoreCase = true)))
                }
                if (fileMatch != null && clickNodeOrParent(fileMatch)) {
                    task.audioStep = AudioStep.CONFIRM_SEND
                    task.attempts = 0
                    scheduleTick(480L)
                    return
                }

                // B. Inside WhatsApp's Document screen, tap "Browse documents" / "Browse other docs" if shown
                if (currentPkg == task.targetPackage && !task.browseTapped && !task.searchTyped) {
                    val browseBtn = findNodeByPredicate(root) { n ->
                        val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
                        val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                        t.contains("browse documents") ||
                            t.contains("browse other docs") ||
                            t.contains("choose document") ||
                            t.contains("অন্যান্য ডকুমেন্ট") ||
                            d.contains("browse documents") ||
                            d.contains("browse other docs")
                    }
                    if (browseBtn != null && clickNodeOrParent(browseBtn)) {
                        task.browseTapped = true
                        task.searchTapped = false
                        task.searchTyped = false
                        task.attempts = 0
                        scheduleTick(620L)
                        return
                    }
                }

                // C. Optional: tap "Audio" filter chip inside documentsui or WhatsApp Document picker
                if (!task.audioFilterTapped && !task.searchTyped) {
                    val inPickerScreen = isFilePickerPackage(currentPkg) || task.attempts >= 1
                    if (inPickerScreen) {
                        val audioChip = findNodeByPredicate(root) { n ->
                            val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
                            val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                            val cls = n.className?.toString().orEmpty()
                            val isLabel = t == "audio" || t == "অডিও" || d == "audio" || d == "অডিও"
                            !cls.contains("EditText") && isLabel && (n.isClickable || n.parent?.isClickable == true)
                        }
                        if (audioChip != null && clickNodeOrParent(audioChip)) {
                            task.audioFilterTapped = true
                            scheduleTick(520L)
                            return
                        }
                    }
                }

                // D. Use Search box (works in BOTH WhatsApp picker AND Android documentsui!)
                if (!task.searchTyped) {
                    val searchInput = findByViewIds(
                        root,
                        listOf(
                            "${currentPkg}:id/search_src_text",
                            "com.whatsapp:id/search_src_text",
                            "com.whatsapp.w4b:id/search_src_text",
                            "com.google.android.documentsui:id/search_src_text",
                            "com.android.documentsui:id/search_src_text",
                            "androidx.appcompat:id/search_src_text"
                        )
                    ) ?: findNodeByPredicate(root) { n ->
                        val cls = n.className?.toString().orEmpty()
                        val hint = n.hintText?.toString()?.lowercase().orEmpty()
                        cls.contains("EditText") && (hint.contains("search") || hint.contains("খুঁজ") || task.searchTapped)
                    }

                    if (searchInput != null) {
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, token)
                        }
                        searchInput.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        if (searchInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                            task.searchTyped = true
                            markActed()
                            scheduleTick(700L)
                            return
                        }
                    } else if (!task.searchTapped) {
                        val searchBtn = findByViewIds(
                            root,
                            listOf(
                                "${currentPkg}:id/menuitem_search",
                                "${currentPkg}:id/option_menu_search",
                                "com.whatsapp:id/menuitem_search",
                                "com.whatsapp.w4b:id/menuitem_search",
                                "com.google.android.documentsui:id/option_menu_search",
                                "com.android.documentsui:id/option_menu_search"
                            )
                        ) ?: findNodeByPredicate(root) { n ->
                            val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                            d == "search" || d == "খুঁজুন" || d.contains("search")
                        }
                        if (searchBtn != null && clickNodeOrParent(searchBtn)) {
                            task.searchTapped = true
                            scheduleTick(420L)
                            return
                        }
                    }
                }

                // Scroll down once if file is just below the fold
                if (task.attempts >= 3 && tryScrollForward(root)) {
                    task.attempts++
                    scheduleTick(380L)
                    return
                }

                task.attempts++
                scheduleTick(380L)
            }

            AudioStep.CONFIRM_SEND -> {
                if (currentPkg != task.targetPackage) {
                    // Still transitioning back from documentsui to WhatsApp
                    task.attempts++
                    scheduleTick(320L)
                    return
                }

                val dialogSend = findByViewIds(root, listOf("android:id/button1"))
                if (dialogSend != null) {
                    val txt = dialogSend.text?.toString()?.trim()?.lowercase().orEmpty()
                    if (txt.isEmpty() || txt.contains("send") || txt.contains("পাঠান") || txt == "ok") {
                        if (clickNodeOrParent(dialogSend)) {
                            task.confirmTaps++
                            if (txt.contains("send") || txt.contains("পাঠান") || task.confirmTaps >= 2) {
                                clearTask()
                            } else {
                                scheduleTick(420L)
                            }
                            return
                        }
                    }
                }

                val sendBtn = findSendButton(root, task.targetPackage)
                if (sendBtn != null && clickNodeOrParent(sendBtn)) {
                    clearTask()
                    return
                }

                task.attempts++
                scheduleTick(300L)
            }
        }
    }

    private fun handleIntentFallback(task: AutoSendTask) {
        val active = rootInActiveWindow ?: run {
            scheduleTick(260L)
            return
        }
        val activePkg = active.packageName?.toString().orEmpty()

        if (activePkg == "android" || activePkg.contains("intentresolver")) {
            val pick = findNodeByPredicate(active) { n ->
                val txt = n.text?.toString()?.trim().orEmpty()
                if (task.targetPackage == "com.whatsapp.w4b") {
                    txt.contains("WhatsApp Business", ignoreCase = true)
                } else if (task.targetPackage == "com.whatsapp") {
                    txt.equals("WhatsApp", ignoreCase = true)
                } else {
                    false
                }
            }
            if (pick != null && clickNodeOrParent(pick)) {
                scheduleTick(420L)
                return
            }
        }

        val root = getRootForPackage(task.targetPackage) ?: active
        if (root.packageName?.toString() != task.targetPackage) {
            scheduleTick(260L)
            return
        }

        if (task.chatTitle.isNotBlank() && !task.contactTapped) {
            val contactNode = findNodeByPredicate(root) { n ->
                val txt = n.text?.toString()?.trim().orEmpty()
                txt.equals(task.chatTitle, ignoreCase = true) ||
                    (task.chatTitle.length >= 3 && txt.contains(task.chatTitle, ignoreCase = true))
            }
            if (contactNode != null && clickNodeOrParent(contactNode)) {
                task.contactTapped = true
                scheduleTick(360L)
                return
            }
        }

        if (task.caption.isNotBlank() && !task.captionApplied && !task.isAudio) {
            if (setCaptionText(root, task.targetPackage, task.caption)) {
                task.captionApplied = true
                scheduleTick(260L)
                return
            }
        }

        val sendBtn = findSendButton(root, task.targetPackage)
        if (sendBtn != null && (task.contactTapped || !task.isAudio)) {
            if (clickNodeOrParent(sendBtn)) {
                clearTask()
                return
            }
        }

        task.attempts++
        scheduleTick(300L)
    }
}
