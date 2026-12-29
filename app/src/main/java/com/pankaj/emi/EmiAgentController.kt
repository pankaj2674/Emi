package com.pankaj.emi

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * Vision AI Action Loop:
 * User command -> Screenshot + UI tree API ko -> Model se JSON action -> Execute -> repeat
 * Max 20 steps. Sensitive actions par pehle user confirmation (Allow/Cancel).
 */
class EmiAgentController(
    private val appContext: Context,
    private val apiClient: VisionApiClient = VisionApiClient()
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    // Overlay se bor jane wale callbacks (sab Main thread par fire hote hain)
    var onStatus: (String) -> Unit = {}
    var onDone: (String) -> Unit = {}
    var onError: (String) -> Unit = {}
    /** Sensitive action: overlay par Allow/Cancel row dikhao */
    var onConfirmNeeded: (String) -> Unit = {}

    private var pendingConfirm: CompletableDeferred<Boolean>? = null
    private var pendingAnswer: CompletableDeferred<String?>? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isWaitingForUser: Boolean = false
        private set

    fun start(userGoalRaw: String) {
        val goal = userGoalRaw.trim()
        if (goal.isBlank()) {
            onStatus("Pehle kuch likho ya Mic se bolo")
            return
        }
        cancelInternal(silent = true)

        val service = EmiAccessibilityService.instance
        if (service == null) {
            onError("Accessibility service ON nahi hai. MainActivity se ON karo.")
            return
        }

        val settings = SettingsStore(appContext)
        val baseUrl = settings.baseUrl
        val model = settings.model
        val apiKey = settings.apiKey
        if (apiKey.isBlank()) {
            onError("API Key save nahi hai. MainActivity mein AI Settings mein key daal kar Save karo.")
            return
        }

        isRunning = true
        isWaitingForUser = false
        job = scope.launch {
            runLoop(service, goal, baseUrl, model, apiKey)
        }
    }

    /** Overlay "Stop" button */
    fun stop() = cancelInternal(silent = false)

    fun resolveConfirmation(allowed: Boolean) {
        pendingConfirm?.complete(allowed)
    }

    /** Jab agent ask_user par ruka ho to overlay ka text/jawab yahan aata hai */
    fun submitUserAnswer(answer: String?) {
        pendingAnswer?.complete(answer)
    }

    private fun cancelInternal(silent: Boolean) {
        job?.cancel()
        job = null
        pendingConfirm?.complete(false)
        pendingConfirm = null
        pendingAnswer?.complete(null)
        pendingAnswer = null
        val wasRunning = isRunning
        isRunning = false
        isWaitingForUser = false
        if (!silent && wasRunning) {
            onStatus("Stop kar diya")
            onDone("Task rok diya gaya")
        }
    }

    private suspend fun runLoop(
        service: EmiAccessibilityService,
        initialGoal: String,
        baseUrl: String,
        model: String,
        apiKey: String
    ) {
        var goal = initialGoal
        val history = mutableListOf<String>()

        try {
            onStatus("Screen dekh raha hoon…")

            for (step in 1..MAX_STEPS) {
                currentCoroutineContext().ensureActive()

                // 1) Screen capture + UI tree
                val screenshot = service.takeScreenshotJpegBase64()
                    ?: throw IllegalStateException("Screenshot nahi mila. Accessibility ON hai kya?")
                val uiJson = service.getUiTreeJson()
                val metrics = appContext.resources.displayMetrics

                // 2) Model se agla action
                val action = apiClient.nextAction(
                    baseUrl = baseUrl,
                    model = model,
                    apiKey = apiKey,
                    userGoal = goal,
                    screenshotJpegBase64 = screenshot,
                    uiTreeJson = uiJson,
                    screenWidthPx = metrics.widthPixels,
                    screenHeightPx = metrics.heightPixels,
                    history = history.toList()
                )

                val statusText = action.status.ifBlank { defaultStatus(action) }
                onStatus(statusText)
                history.add(
                    "Step $step: action=${action.action} x=${action.x} y=${action.y} " +
                        "x2=${action.x2} y2=${action.y2} text='${action.text}' " +
                        "package='${action.packageName}' status='$statusText'"
                )

                // 3) Sensitive safety rule — pehle confirm, phir action
                if (action.action !in setOf("done", "wait", "back", "home")) {
                    val reason = sensitiveReason(action, uiJson)
                    if (reason != null) {
                        onStatus("Ruko — confirmation chahiye")
                        val allowed = askConfirmation(reason)
                        currentCoroutineContext().ensureActive()
                        if (!allowed) {
                            finishDone("Cancel kar diya gaya. Kuch nahi kiya.")
                            return
                        }
                        onStatus(statusText)
                    }
                }

                // 4) Action execute karo
                when (action.action) {
                    "tap" -> {
                        val ok = service.tap(action.x, action.y)
                        if (!ok) onStatus("Tap nahi ho paya, dobara try karta hoon…")
                    }

                    "type" -> {
                        val ok = service.typeText(action.text)
                        if (!ok) onStatus("Text likh nahi paya. Pehle text box par tap karke dekho.")
                    }

                    "swipe" -> service.swipe(
                        action.x.toFloat(), action.y.toFloat(),
                        action.x2.toFloat(), action.y2.toFloat()
                    )

                    "scroll" -> {
                        val dir = action.text.lowercase().ifBlank {
                            when {
                                action.y2 > action.y -> "up"
                                action.y2 < action.y && action.y2 != 0 -> "down"
                                else -> "down"
                            }
                        }
                        service.scroll(dir)
                    }

                    "open_app" -> {
                        val target = action.packageName.ifBlank { action.text }
                        val ok = service.openApp(target)
                        if (!ok) {
                            onStatus("'$target' app nahi mili")
                        }
                    }

                    "back" -> service.back()
                    "home" -> service.home()

                    "wait" -> {
                        val ms = action.text.toLongOrNull()
                            ?: if (action.x > 0) action.x.toLong() else 1000L
                        service.waitMs(ms)
                    }

                    "ask_user" -> {
                        val question = action.text.ifBlank { statusText }
                        onStatus(question)
                        isWaitingForUser = true
                        onConfirmNeeded("") // overlay ko batao: input focus ready rakhe
                        val deferred = CompletableDeferred<String?>().also { pendingAnswer = it }
                        val answer = try {
                            deferred.await()
                        } finally {
                            isWaitingForUser = false
                            pendingAnswer = null
                        }
                        currentCoroutineContext().ensureActive()
                        if (answer.isNullOrBlank()) {
                            finishDone("User ne jawab nahi diya, task rok diya.")
                            return
                        }
                        goal = "$goal | User ne jawab diya: $answer"
                        history.add("User jawab: $answer")
                        onStatus("Samajh gaya, aage badhta hoon…")
                    }

                    "done" -> {
                        finishDone(
                            action.text.ifBlank { statusText }
                                .ifBlank { "Done" }
                        )
                        return
                    }
                }

                // Screen settle hone ka time
                delay(750)
            }

            finishDone("20 steps complete ho gaye, kaam adhoora lag raha hai. Panel mein dobara bolo to aage badhunga.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Kuch galat ho gaya"
            onStatus("Error: $msg")
            isRunning = false
            isWaitingForUser = false
            onError(msg)
        } finally {
            isRunning = false
            isWaitingForUser = false
        }
    }

    private suspend fun askConfirmation(reason: String): Boolean {
        onConfirmNeeded(reason)
        val deferred = CompletableDeferred<Boolean>().also { pendingConfirm = it }
        return try {
            deferred.await()
        } finally {
            pendingConfirm = null
        }
    }

    private fun finishDone(message: String) {
        onStatus(message)
        isRunning = false
        isWaitingForUser = false
        onDone(message)
    }

    private fun defaultStatus(action: EmiAction): String = when (action.action) {
        "tap" -> "Button dhoondh raha hoon…"
        "type" -> "Text likh raha hoon…"
        "swipe" -> "Swipe kar raha hoon…"
        "scroll" -> "Scroll kar raha hoon…"
        "open_app" -> "${action.packageName.ifBlank { action.text }.ifBlank { "App" }} khol raha hoon…"
        "back" -> "Wapas ja raha hoon…"
        "home" -> "Home ja raha hoon…"
        "wait" -> "Thoda ruk raha hoon…"
        "ask_user" -> "Ek sawal poochna hai…"
        else -> "Done"
    }

    // ------------------------------------------------------------------
    // Sensitive detection
    // ------------------------------------------------------------------

    private fun sensitiveReason(action: EmiAction, uiJson: String): String? {
        val root = try {
            JSONObject(uiJson)
        } catch (e: Exception) {
            return null
        }
        val pkg = root.optString("package").lowercase()
        val nodes = root.optJSONArray("nodes") ?: return null

        // Screen par maujood saare text/desc ikatthe
        val screenText = StringBuilder()
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            screenText.append(' ')
                .append(n.optString("text").lowercase()).append(' ')
                .append(n.optString("desc").lowercase())
        }
        val all = screenText.toString()

        val isPasswordScreen = listOf(
            "password", "otp", "one-time", "one time password",
            "enter pin", "verification code", "confirm your pin"
        ).any { all.contains(it) }

        val isPaymentPackage = listOf(
            "bank", "phonepe", "google.android.apps.nbu",
            "bhim", "wallet", "paytm", "cred"
        ).any { pkg.contains(it) }

        // Tap target element (jo node tap coordinate par hai)
        val tappedLabel = if (action.action == "tap") {
            labelAt(nodes, action.x, action.y)
        } else {
            ""
        }
        val tappedLower = tappedLabel.lowercase()

        val dangerousWords = listOf(
            "send", "pay now", "payment", "pay ", "delete", "transfer",
            "buy now", "purchase", "remove account"
        )

        return when {
            // WhatsApp Send button — sabse khaas case
            pkg == "com.whatsapp" && action.action == "tap" &&
                (tappedLower.contains("send") || tappedLower == "send") ->
                "WhatsApp par message Send karne ja raha hoon: '$tappedLabel'. Bhejun?"

            // Password/OTP screen par kuch bhi tap/type karne se pehle
            isPasswordScreen && action.action in setOf("tap", "type") ->
                "Ye password/OTP wali screen lagti hai. Pehle confirm karo."

            // Payment app mein tap/type
            isPaymentPackage && action.action in setOf("tap", "type") ->
                "Ye payment/banking app lagta hai. Action se pehle confirm karo."

            // Tap kisi dangerous-word wale button par
            action.action == "tap" && dangerousWords.any { tappedLower.contains(it) } ->
                "Sensitive button hai: '$tappedLabel'. Pakka karun?"

            // Type karte waqt text mein hi raz (password/otp/pay) — reason mein text mat dikhao
            action.action == "type" && listOf("otp", "password").any {
                action.text.lowercase().contains(it)
            } ->
                "Sensitive text type kar raha hoon. Confirm karo."

            else -> null
        }
    }

    private fun labelAt(nodes: org.json.JSONArray, x: Int, y: Int): String {
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            val bounds = n.optJSONArray("bounds") ?: continue
            if (bounds.length() < 4) continue
            val left = bounds.optInt(0); val top = bounds.optInt(1)
            val right = bounds.optInt(2); val bottom = bounds.optInt(3)
            if (x in left..right && y in top..bottom) {
                val text = n.optString("text")
                val desc = n.optString("desc")
                return text.ifBlank { desc }
            }
        }
        return ""
    }

    companion object {
        const val MAX_STEPS = 20
    }
}
