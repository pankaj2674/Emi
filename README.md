# Emi

Lightweight universal AI phone assistant for Android 11+ (package: `com.pankaj.emi`).
Koi glow/rainbow/mascot animation nahi — sirf saaf sa chhota "E" bubble.

## Setup

1. MainActivity kholo, teeno permissions ON karo:
   - Overlay (floating bubble)
   - Accessibility — "Emi Assistant" ON karo
   - Microphone
2. AI Settings mein apna API Base URL, Model aur API Key daal kar **Save** karo.
   Key `EncryptedSharedPreferences` mein sirf device par save hoti hai, code mein hardcoded nahi hai.
   - OpenAI-compatible: Base URL `https://api.openai.com/v1`, Model `gpt-4o-mini`
   - Gemini: Base URL `https://generativelanguage.googleapis.com/v1beta`, Model `gemini-2.0-flash`
3. **Start Emi bubble** dabao. Screen par "E" bubble dikhega.
4. Bubble par tap karke Mic se bolo (Hindi default, fallback English) ya command type karke **Karo** dabao.

Emi har step par screenshot (max 720px JPEG) + UI tree API ko bhejta hai, model se ek JSON action leta hai
(`tap|type|swipe|scroll|open_app|back|home|wait|ask_user|done`), use execute karta hai.
Max 20 steps ke baad ruk jata hai.

**Safety:** WhatsApp Send, payment, delete, ya password/OTP screen par action lene se pehle
bubble panel par **Allow / Cancel** confirmation aayega.

## Build

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions workflow (`.github/workflows/android-build.yml`) push par
debug APK bana kar artifact mein upload karta hai.

## Notes

- minSdk 30, targetSdk 34, Kotlin, koi Compose nahi — app halka rakha gaya hai.
- Voice: `SpeechRecognizer` (hi-IN, fallback en-IN). TTS sirf task complete/error par bolta hai.
