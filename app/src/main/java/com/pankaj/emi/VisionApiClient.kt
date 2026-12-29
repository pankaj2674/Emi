package com.pankaj.emi

import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Model se mila ek step. Tap coordinates UI tree ke asal-screen center pixels hote hain. */
data class EmiAction(
    val status: String = "",
    val action: String = "done",
    val x: Int = 0,
    val y: Int = 0,
    val x2: Int = 0,
    val y2: Int = 0,
    val text: String = "",
    val packageName: String = ""
)

/**
 * OpenAI-compatible (/chat/completions) aur Gemini (generativelanguage)
 * dono endpoints support karta hai. Model se strictly JSON action mangta hai.
 *
 * NOTE coordinates par: screenshot max 720px wide bheja jata hai, lekin UI tree
 * ke bounds/center asal screen pixels mein hain. Isliye system prompt model ko
 * bolta hai ki tap ke liye UI tree ke center use kare, screenshot sirf dekhne ke liye hai.
 */
class VisionApiClient(private val http: OkHttpClient = defaultClient()) {

    suspend fun nextAction(
        baseUrl: String,
        model: String,
        apiKey: String,
        userGoal: String,
        screenshotJpegBase64: String?,
        uiTreeJson: String,
        screenWidthPx: Int,
        screenHeightPx: Int,
        history: List<String>
    ): EmiAction = withContext(Dispatchers.IO) {
        val base = baseUrl.trim().trimEnd('/')
        require(base.isNotBlank()) { "API Base URL khaali hai. MainActivity mein settings save karo." }
        require(model.isNotBlank()) { "Model Name khaali hai." }
        require(apiKey.isNotBlank()) { "API Key khaali hai. MainActivity mein settings save karo." }

        val isGemini = base.contains("generativelanguage.googleapis.com")
        val prompt = buildPrompt(userGoal, uiTreeJson, screenWidthPx, screenHeightPx, history)

        val rawText = if (isGemini) {
            callGemini(base, model, apiKey, prompt, screenshotJpegBase64)
        } else {
            callOpenAICompatible(base, model, apiKey, prompt, screenshotJpegBase64)
        }
        parseAction(rawText)
    }

    private fun buildPrompt(
        userGoal: String,
        uiTreeJson: String,
        screenWidthPx: Int,
        screenHeightPx: Int,
        history: List<String>
    ): String {
        val historyText = if (history.isEmpty()) "(abhi tak koi step nahi)" else history.joinToString("\n")
        return """
Tum Emi ho, ek universal AI phone assistant. User ne tumhe phone control karne ko kaha hai.
Pichli screenshot + UI tree dekh kar AGLa EK hi action JSON mein do. Koi explanation nahi, sirf JSON.

User ka kaam: $userGoal

Ab tak ke steps:
$historyText

Screen size (asal pixels): ${screenWidthPx} x ${screenHeightPx}
Screenshot tumhe sirf dekhne ke liye hai (720px wide). TAP / SWIPE ke coordinates hamesha UI tree ke "center" [x,y] se lo — wahi asal screen pixels hain aur exact button tak le jayenge. Agar UI tree mein sahi element na mile tabhi screenshot dekh kar andaaze se coordinate do.

UI tree (package + clickable/editable elements):
$uiTreeJson

Sirf ye JSON object return karo, kuch aur nahi:
{"status":"Hindi mein chhota status, jaise: Chrome khol raha hoon","action":"tap|type|swipe|scroll|open_app|back|home|wait|ask_user|done","x":0,"y":0,"x2":0,"y2":0,"text":"","package":""}

Rules:
- action="tap": x,y = target element ka center (UI tree se). Button dhoondhna UI tree se karo, screenshot se nahi.
- action="type": text = jo likhna hai. Pehle sahi text box par tap karo, phir type karo.
- action="swipe": x,y se x2,y2 tak swipe karo.
- action="scroll": text mein direction do: "up" ya "down" (screen content ghumane ke liye). x,y ko screen ke center par rakho.
- action="open_app": package mein app ka naam ya package do, jaise "Chrome" ya "com.whatsapp". text bhi app ka naam de sakte ho.
- action="wait": text mein milliseconds do (jaise "1200"), ya x mein ms rakho.
- action="ask_user": jab bina user ki jaankari ke aage nahi badh sakte (jaise kis ko message bhejna hai) to status/text mein sawal poochho.
- action="done": kaam poora ho gaya ho tabhi. text/status mein Hindi mein result batao.
- Ek step mein ek hi action. Galat button par tap mat karo; CSS/class dhyaan se padho.
- Password, OTP, payment, delete ya WhatsApp Send jaisa sensitive action lagen to bhi JSON hi do — app pehle user se confirmation lega.
""".trimIndent()
    }

    private fun callOpenAICompatible(
        base: String,
        model: String,
        apiKey: String,
        prompt: String,
        screenshotJpegBase64: String?
    ): String {
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val content = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        if (!screenshotJpegBase64.isNullOrBlank()) {
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$screenshotJpegBase64")
                            .put("detail", "low")
                    )
            )
        }

        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", "Tum Emi ho, ek universal AI phone assistant. Hamesha sirf valid JSON return karo.")
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", content)
                    )
            )
            .toString()

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_TYPE))
            .build()

        val text = execute(request)
        val root = JSONObject(text)
        val choices = root.optJSONArray("choices")
            ?: throw IOException("API response mein 'choices' nahi mila: ${text.take(300)}")
        val message = choices.optJSONObject(0)?.optJSONObject("message")
            ?: throw IOException("API response khaali hai: ${text.take(300)}")
        return message.optString("content")
    }

    private fun callGemini(
        base: String,
        model: String,
        apiKey: String,
        prompt: String,
        screenshotJpegBase64: String?
    ): String {
        val endpointWithoutKey = if (base.contains(":generateContent")) {
            base
        } else {
            "$base/models/$model:generateContent"
        }
        val separator = if (endpointWithoutKey.contains("?")) "&" else "?"
        val endpoint = endpointWithoutKey + separator +
            "key=" + URLEncoder.encode(apiKey, "UTF-8")

        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (!screenshotJpegBase64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", screenshotJpegBase64)
                )
            )
        }

        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put("text", "Tum Emi ho, ek universal AI phone assistant. Hamesha sirf valid JSON return karo.")
                    )
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put("parts", parts)
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.1)
            )
            .toString()

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_TYPE))
            .build()

        val text = execute(request)
        val root = JSONObject(text)
        val candidates = root.optJSONArray("candidates")
            ?: throw IOException("Gemini response mein 'candidates' nahi mila: ${text.take(300)}")
        val partsArr = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: throw IOException("Gemini response khaali hai: ${text.take(300)}")
        val sb = StringBuilder()
        for (i in 0 until partsArr.length()) {
            sb.append(partsArr.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString()
    }

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("API error ${resp.code}: ${bodyText.take(400)}")
            }
            if (bodyText.isBlank()) throw IOException("API response khaali aaya")
            return bodyText
        }
    }

    private fun parseAction(raw: String): EmiAction {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "Model ne valid JSON nahi diya: ${raw.take(200)}" }
        val obj = JSONObject(raw.substring(start, end + 1))

        val action = obj.optString("action", "done").lowercase().trim()
            .ifBlank { "done" }
        val known = setOf(
            "tap", "type", "swipe", "scroll", "open_app",
            "back", "home", "wait", "ask_user", "done"
        )
        return EmiAction(
            status = obj.optString("status").trim(),
            action = if (action in known) action else "done",
            x = obj.optInt("x", 0),
            y = obj.optInt("y", 0),
            x2 = obj.optInt("x2", 0),
            y2 = obj.optInt("y2", 0),
            text = obj.optString("text").trim(),
            packageName = obj.optString("package").trim()
        )
    }

    companion object {
        private val JSON_TYPE = "application/json".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
}
