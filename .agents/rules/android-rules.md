# Android Voice Agent — Engineering Rules

## 1. Execution & Phase Discipline
- Follow `PLAN.md` strictly. Implement **only the requested phase** and stop for user testing.
- Do not refactor working code from previous phases unless fixing a verified bug.
- Before finishing any task, verify the project compiles cleanly (`./gradlew assembleDebug`).

## 2. Minimalism & Dependencies
- Use **Kotlin** and **Jetpack Compose (Material 3)** only. Do not use XML layouts (except `accessibility_service_config.xml`).
- Keep dependencies minimal: `OkHttp`, `Kotlin Coroutines`, and standard Android/Compose libraries.
- **No heavy frameworks:** Do not add Hilt, Dagger, Retrofit, or Firebase unless explicitly requested. Use simple manual dependency passing or lightweight singletons.

## 3. Kotlin & Null-Safety Standards
- Zero `!!` (non-null assertion) operators. Use safe calls (`?.`), Elvis operators (`?:`), and early returns.
- Never swallow exceptions silently; log them with a consistent tag (e.g., `Log.e("VoiceAgent", ...)`).
- Keep functions small, single-purpose, and readable. Prefer flat control flow over deep nesting.

## 4. AccessibilityService & Service Stability
- Always check `rootInActiveWindow` for `null` before traversing the UI tree.
- Clear cached `AccessibilityNodeInfo` maps before every new screen capture to prevent memory leaks.
- Never run network calls or `Thread.sleep()` on the main thread. Use `CoroutineScope(Dispatchers.IO)` and `delay()` for the agent loop; switch to `Dispatchers.Main` only for UI/Overlay/TTS updates.
- Wrap `SpeechRecognizer`, `WindowManager`, and `AccessibilityService` actions in `try-catch` blocks so edge-case Android OS exceptions never crash the foreground service.

## 5. UI & UX (Jetpack Compose)
- Keep the UI clean, minimal, and functional—no unnecessary animations or decorative clutter.
- All permission states (Accessibility, Microphone, Overlay) must refresh automatically in `ON_RESUME` when the user returns from Android Settings.
- Always provide an immediate, visible way to stop the active agent loop.