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

/**
 * Optional Accessibility helper that powers 1-tap auto-send directly inside the
 * currently open WhatsApp / WhatsApp Business / Dual WhatsApp Business chat:
 *  - Voice notes: runs Attach -> Audio -> exact PK_* file -> Send right INSIDE the chat,
 *    never leaving the chat and never popping up "Complete action using".
 *  - Images & Product Catalog: after commitContent() opens the in-chat preview, verifies
 *    the caption is filled and automatically clicks the Send button.
 *  - Intent fallback: resolves app/contact picker automatically when ACTION_SEND is used.
 */
class PinKeyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PinKeyAccessibilityService? = null

        fun isEnabled(): Boolean = instance != null
    }

    private enum class Mode {
        AUDIO_IN_CHAT,
        DIRECT_PREVIEW,
        INTENT_FALLBACK
    }

    private enum class AudioStep {
        TAP_ATTACH,
        TAP_AUDIO,
        PICK_AUDIO,
        CONFIRM_SEND
    }

    private data class AutoSendTask(
        val mode: Mode,
        val targetPackage: String,
        val createdAtMs: Long,
        val timeoutMs: Long,
        val displayName: String = "",
        val titleHint: String = "",
        val chatTitle: String = "",
        val caption: String = "",
        val isAudio: Boolean = false,
        var audioStep: AudioStep = AudioStep.TAP_ATTACH,
        var searchTriggered: Boolean = false,
        var contactTapped: Boolean = false,
        var captionApplied: Boolean = false,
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
            "${targetPackage}:id/toolbar_title"
        )
        for (id in ids) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            val txt = nodes?.firstOrNull()?.text?.toString()?.trim()
            if (!txt.isNullOrBlank()) return txt
        }
        return null
    }

    fun armAudioInChatAutoSend(
        targetPackage: String,
        displayName: String,
        titleHint: String
    ) {
        clearTask()
        activeTask = AutoSendTask(
            mode = Mode.AUDIO_IN_CHAT,
            targetPackage = targetPackage,
            createdAtMs = System.currentTimeMillis(),
            timeoutMs = 15_000L,
            displayName = displayName,
            titleHint = titleHint,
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
            timeoutMs = 8_000L,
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
            timeoutMs = 12_000L,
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val task = activeTask ?: return
        if (System.currentTimeMillis() - task.createdAtMs > task.timeoutMs) {
            clearTask()
            return
        }
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        scheduleTick(120L)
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
            // fallback to active root
        }
        return active
    }

    private fun canAct(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastActionMs < 280L) return false
        return true
    }

    private fun markActed() {
        lastActionMs = System.currentTimeMillis()
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.isEnabled) {
                val ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) {
                    markActed()
                    return true
                }
            }
            cur = cur.parent
            depth++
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
        if (node.isVisibleToUser && predicate(node)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeByPredicate(node.getChild(i), predicate)
            if (found != null) return found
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

    private fun processActiveTask() {
        val task = activeTask ?: return
        if (System.currentTimeMillis() - task.createdAtMs > task.timeoutMs) {
            clearTask()
            return
        }
        if (!canAct()) {
            scheduleTick(180L)
            return
        }

        when (task.mode) {
            Mode.DIRECT_PREVIEW -> handleDirectPreview(task)
            Mode.AUDIO_IN_CHAT -> handleAudioInChat(task)
            Mode.INTENT_FALLBACK -> handleIntentFallback(task)
        }
    }

    private fun handleDirectPreview(task: AutoSendTask) {
        val root = getRootForPackage(task.targetPackage)
        if (root == null || root.packageName?.toString() != task.targetPackage) {
            scheduleTick(220L)
            return
        }

        // Wait until the media preview caption box or non-chat send button appears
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

        // Avoid tapping WhatsApp's empty-chat mic/send button before preview opens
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

    private fun handleAudioInChat(task: AutoSendTask) {
        val root = getRootForPackage(task.targetPackage)
        if (root == null || root.packageName?.toString() != task.targetPackage) {
            scheduleTick(240L)
            return
        }

        when (task.audioStep) {
            AudioStep.TAP_ATTACH -> {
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
                    task.audioStep = AudioStep.TAP_AUDIO
                    task.attempts = 0
                    scheduleTick(340L)
                } else {
                    task.attempts++
                    scheduleTick(260L)
                }
            }

            AudioStep.TAP_AUDIO -> {
                val audioItem = findNodeByPredicate(root) { n ->
                    val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    txt == "audio" || txt == "অডিও" || desc == "audio" || desc == "অডিও"
                }
                if (audioItem != null && clickNodeOrParent(audioItem)) {
                    task.audioStep = AudioStep.PICK_AUDIO
                    task.attempts = 0
                    scheduleTick(520L)
                } else {
                    task.attempts++
                    scheduleTick(280L)
                }
            }

            AudioStep.PICK_AUDIO -> {
                val stem = task.displayName.substringBeforeLast(".")
                val tokenMatch = findNodeByPredicate(root) { n ->
                    val txt = n.text?.toString().orEmpty()
                    val desc = n.contentDescription?.toString().orEmpty()
                    txt.contains(task.displayName, ignoreCase = true) ||
                        desc.contains(task.displayName, ignoreCase = true) ||
                        (stem.length >= 6 && (txt.contains(stem, ignoreCase = true) || desc.contains(stem, ignoreCase = true)))
                }
                if (tokenMatch != null && clickNodeOrParent(tokenMatch)) {
                    task.audioStep = AudioStep.CONFIRM_SEND
                    task.attempts = 0
                    scheduleTick(380L)
                    return
                }

                // Trigger the Audio picker's Search icon once so the exact PK_* voice file jumps to top
                if (!task.searchTriggered && task.attempts >= 1) {
                    val searchInput = findByViewIds(
                        root,
                        listOf(
                            "${task.targetPackage}:id/search_src_text",
                            "com.whatsapp:id/search_src_text",
                            "com.whatsapp.w4b:id/search_src_text",
                            "androidx.appcompat:id/search_src_text"
                        )
                    )
                    if (searchInput != null) {
                        val query = stem.take(10)
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
                        }
                        if (searchInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                            task.searchTriggered = true
                            markActed()
                            scheduleTick(520L)
                            return
                        }
                    } else {
                        val searchBtn = findByViewIds(
                            root,
                            listOf(
                                "${task.targetPackage}:id/menuitem_search",
                                "com.whatsapp:id/menuitem_search",
                                "com.whatsapp.w4b:id/menuitem_search"
                            )
                        ) ?: findNodeByPredicate(root) { n ->
                            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                            desc == "search" || desc == "খুঁজুন"
                        }
                        if (searchBtn != null && clickNodeOrParent(searchBtn)) {
                            scheduleTick(320L)
                            return
                        }
                    }
                }

                task.attempts++
                scheduleTick(360L)
            }

            AudioStep.CONFIRM_SEND -> {
                val confirmBtn = findByViewIds(
                    root,
                    listOf(
                        "android:id/button1",
                        "${task.targetPackage}:id/send",
                        "com.whatsapp:id/send",
                        "com.whatsapp.w4b:id/send"
                    )
                ) ?: findSendButton(root, task.targetPackage)

                if (confirmBtn != null && clickNodeOrParent(confirmBtn)) {
                    // WhatsApp audio confirmation dialog may dismiss into preview with a second Send button
                    val txt = confirmBtn.text?.toString()?.lowercase().orEmpty()
                    val isDialogOk = confirmBtn.viewIdResourceName == "android:id/button1" &&
                        !txt.contains("send") && !txt.contains("পাঠান")
                    if (isDialogOk && task.attempts < 1) {
                        task.attempts++
                        scheduleTick(360L)
                    } else {
                        clearTask()
                    }
                    return
                }

                task.attempts++
                scheduleTick(280L)
            }
        }
    }

    private fun handleIntentFallback(task: AutoSendTask) {
        val active = rootInActiveWindow ?: run {
            scheduleTick(260L)
            return
        }
        val activePkg = active.packageName?.toString().orEmpty()

        // Step 1: If Dual-App / Resolver chooser popped up, auto-pick WhatsApp Business / target app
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

        // Step 2: Match open chat contact name if on WhatsApp "Send to..." picker
        if (task.chatTitle.isNotBlank() && !task.contactTapped) {
            val contactNode = findNodeByPredicate(root) { n ->
                val txt = n.text?.toString()?.trim().orEmpty()
                txt.equals(task.chatTitle, ignoreCase = true)
            }
            if (contactNode != null && clickNodeOrParent(contactNode)) {
                task.contactTapped = true
                scheduleTick(360L)
                return
            }
        }

        // Step 3: Fill caption if preview screen appears, then tap Send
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
