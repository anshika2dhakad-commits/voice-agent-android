First: Can We Use the Built-in "Hey Gemini" App for Zero Cost?
No—you cannot use the consumer Gemini app as a silent background brain. Android does not allow third-party apps to send hidden screen data to the "Hey Gemini" app or receive structured JSON click commands back from it.
However, you can still run this app at ₹0 (Zero Budget):
Use the Gemini API Free Tier (Google AI Studio): You get an API key with no credit card required and zero risk of surprise charges (if you ever hit a limit, requests simply pause until the next day). Models like Gemini 3.8 Flash and Gemini 3.5 Flash-Lite are free on this tier and handle fast JSON tool-calling well—more than enough for daily personal use.
Use Android's Built-in Voice Engine: Android's native SpeechRecognizer and TextToSpeech are 100% free and require no paid voice APIs.
Master Implementation Plan (Ready for Antigravity)
Copy everything below the divider and paste it into Antigravity (or save it as PLAN.md in your project root). Tell Antigravity: "Follow PLAN.md strictly. Build only Phase 1 first, wait for me to test on my phone, and do not move to Phase 2 until I confirm."
Project Spec: Minimal Voice-Controlled Android Agent
1. Core Principles & Constraints
Zero Cost: Uses Gemini API Free Tier (gemini-3.8-flash via direct REST with OkHttp to avoid heavy SDK bloat) + native Android SpeechRecognizer and TextToSpeech.
Minimal & Bug-Free: Native Kotlin + Jetpack Compose. No unnecessary libraries, no complex animations, strict null-safety, and hard loop limits so the phone never freezes.
Universal Control: Works on any app (Google Keep, Khatabook, WhatsApp, etc.) via Android AccessibilityService—no app-specific APIs required.
Target SDK: minSdk = 26 (Android 8.0), targetSdk = 35.
2. Project File Structure



Plaintext
app/src/main/
├── AndroidManifest.xml
├── res/xml/
│   └── accessibility_service_config.xml
└── java/com/voiceagent/app/
    ├── MainActivity.kt                  # Setup screen (API Key, Permissions, Status)
    ├── accessibility/
    │   ├── AgentAccessibilityService.kt # Core Android AccessibilityService
    │   ├── UiTreeParser.kt              # Converts screen UI into compact JSON
    │   └── ActionExecutor.kt            # Clicks, types, scrolls, opens apps
    ├── brain/
    │   ├── GeminiClient.kt              # Lightweight OkHttp client for Gemini REST API
    │   ├── AgentPrompts.kt              # System prompt + strict JSON action schema
    │   └── AgentController.kt           # Observe -> Think -> Act loop + safety checks
    ├── voice/
    │   ├── VoiceManager.kt              # SpeechRecognizer (STT) + TextToSpeech (TTS)
    │   └── FloatingOverlayService.kt    # Minimal floating mic button over other apps
    └── safety/
        └── SafetyGuard.kt               # Blocks banking/UPI screens & flags Save/Pay/Send


Phase 1: The Foundation (Eyes & Hands)
Goal: Build the minimal app shell, enable AccessibilityService, parse any screen into clean JSON, and verify that the app can programmatically open apps, click buttons, and type text.
Files to Create & Contents
AndroidManifest.xml
Declare permissions: INTERNET, RECORD_AUDIO, SYSTEM_ALERT_WINDOW, QUERY_ALL_PACKAGES (for launching installed apps by name).
Register AgentAccessibilityService with BIND_ACCESSIBILITY_SERVICE permission and android.accessibilityservice.AccessibilityService intent filter.
res/xml/accessibility_service_config.xml
Configure accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged", accessibilityFeedbackType="feedbackGeneric", canRetrieveWindowContent="true", canPerformGestures="true", accessibilityFlags="flagReportViewIds|flagRetrieveInteractiveWindows".
accessibility/UiTreeParser.kt
Write a recursive function parse(rootNode: AccessibilityNodeInfo?): String.
Filter out invisible nodes and empty layout wrappers.
Assign a temporary integer id (1, 2, 3...) to every node that is clickable, editable, scrollable, or has non-empty text/contentDescription.
Store a Map<Int, AccessibilityNodeInfo> in memory for the current screen so the executor can click by id.
Output compact JSON array: [{"id":1,"type":"button","text":"You Gave ₹"},{"id":2,"type":"input","hint":"Enter amount"}].
accessibility/ActionExecutor.kt
openApp(appName: String): Boolean: Fuzzy-matches installed apps via PackageManager and launches the intent.
clickById(id: Int): Boolean: Performs ACTION_CLICK on the mapped node (if not directly clickable, traverses up to the nearest clickable parent).
typeText(id: Int, text: String): Boolean: Focuses the node and sets text via ACTION_SET_TEXT with ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE.
scroll(direction: String): Boolean: Performs ACTION_SCROLL_FORWARD or ACTION_SCROLL_BACKWARD on the first scrollable container.
pressBack() and pressHome() via performGlobalAction.
accessibility/AgentAccessibilityService.kt
Singleton reference instance: AgentAccessibilityService? so other components can call captureScreenJson() and executeAction().
Cleanly recycle/clear old node maps on every new screen capture to prevent memory leaks.
MainActivity.kt
Clean, minimal Compose UI showing:
Accessibility Service status badge (Enabled/Disabled) + button to open Android Accessibility Settings.
A temporary "Test Parse" button that waits 3 seconds, logs the current screen's compact JSON to Logcat.
Phase 1 Verification Test
Install on phone, enable Accessibility Service, open Khatabook or Keep Notes, and verify in Logcat that UiTreeParser outputs a clean, short JSON list of the visible buttons and text fields.
Phase 2: The Zero-Cost Gemini Brain & Agent Loop
Goal: Connect the Gemini Free Tier API and build the autonomous Observe -> Think -> Act loop.
Files to Create & Contents
brain/AgentPrompts.kt
Define a strict system prompt instructing Gemini to act as an Android UI controller.
Force Gemini to reply only in valid JSON matching one of these actions:
{"action": "open_app", "app_name": "Khatabook", "reason": "Opening app"}
{"action": "click", "id": 4, "reason": "Selecting contact Rahul"}
{"action": "type", "id": 7, "text": "500", "reason": "Entering amount"}
{"action": "scroll", "direction": "down", "reason": "Looking for contact"}
{"action": "ask_user", "message": "Ready to save ₹500 for Rahul. Should I tap Save?"}
{"action": "done", "message": "Entry added to Khatabook."}
brain/GeminiClient.kt
Uses OkHttpClient to POST to [https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent?key=apiKey](https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent?key=apiKey).
Sets responseMimeType: "application/json" in generationConfig so Gemini never returns markdown or broken JSON.
Handles HTTP 429 (rate limit) gracefully with a user-friendly message.
brain/AgentController.kt
Runs inside a Kotlin CoroutineScope(Dispatchers.IO).
Maintains a stepHistory: MutableList<String> for the current command.
The Loop (Max 12 steps):
Capture current screen JSON via AgentAccessibilityService.
Send [User Goal + Step History + Current Screen JSON] to GeminiClient.
Parse the returned JSON action.
If done or ask_user, stop the loop and notify the user.
Otherwise, execute the action via ActionExecutor, wait 1200ms for the UI to settle, and repeat.
Update MainActivity.kt
Add a secure input field (saved in SharedPreferences) for the user's Google AI Studio API key.
Add a text box to type a test command (e.g., "Open Keep Notes and write Buy milk") to test the full loop before adding voice.
Phase 2 Verification Test
Enter your free Google AI Studio API key, type "Open Khatabook and search for Rahul", and verify the phone automatically opens Khatabook, taps Search, and types "Rahul".
Phase 3: Floating Overlay & Hands-Free Voice Control
Goal: Control the entire phone by voice from any screen using a minimal floating mic button.
Files to Create & Contents
voice/VoiceManager.kt
Wraps Android SpeechRecognizer (configured for en-IN so Indian names like Khatabook, Rahul, rupees are recognized accurately).
Wraps Android TextToSpeech to speak short confirmations ("Opening Khatabook", "Done", or ask_user questions).
Automatically pauses listening while TTS is speaking so it doesn't hear itself.
voice/FloatingOverlayService.kt
Foreground service with a persistent minimal notification (required by Android so the OS doesn't kill it).
Draws a small, draggable circular floating button (TYPE_APPLICATION_OVERLAY) on top of all apps.
Visual States:
Idle: Dark minimal mic icon.
Listening: Pulsing blue/teal ring.
Working: Subtle spinner + tiny 1-line status pill (e.g., "Tapping Rahul...").
Tap while working = Instant Emergency Stop (cancels the coroutine immediately).
Update MainActivity.kt
Add permission toggles for RECORD_AUDIO and SYSTEM_ALERT_WINDOW ("Display over other apps").
Add a single "Start Assistant" / "Stop Assistant" toggle button.
Phase 3 Verification Test
Turn on the floating bubble, minimize the app, tap the bubble from your home screen, and say: "Open Keep Notes, create a new note, and write Call mom at 6 PM." Verify it executes end-to-end and speaks "Done."
Phase 4: Safety Guardrails & Reliability Polish
Goal: Make the app safe for financial apps (like Khatabook) and prevent accidental taps or infinite loops.
Files to Create & Contents
safety/SafetyGuard.kt
Blocked Packages List: Automatically pauses screen reading if the foreground package is a UPI/Banking app or Password Manager (e.g., com.google.android.apps.nbu.paisa.user, com.phonepe.app, net.one97.paytm).
Action Confirmation Interceptor: Before ActionExecutor.clickById() executes, check the target button's text. If it matches sensitive keywords ("Pay", "Send", "Delete", "Confirm", "Save", "Transfer"), pause the loop, speak "Should I tap [Button Text]?", and wait for the user to say "Yes" before clicking.
Loop & Error Recovery in AgentController.kt
Stuck Detection: If the screen JSON is identical for 2 consecutive steps, tell Gemini in the next prompt: "The previous action did not change the screen. Try a different element or scroll."
Empty Tree Handling: If an app returns 0 clickable nodes, inform the user via TTS ("I can't read this screen") instead of crashing.
Phase 4 Verification Test
Test the full Khatabook flow: "Open Khatabook, go to Rahul, and add 500 rupees that I gave him."
Verify it navigates, enters 500, and pauses to ask for your verbal "Yes" before tapping Save.
