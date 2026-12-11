# Assistant direct voice conversation (Android)

**Status:** Implemented and verified (automated tests, lint, desktop/dev builds, API 35 emulator, and real-device assistant test)
**Related issue:** #668
**Inspected base revision:** `633aadf2d54cfe7e10d927b559fc6b8a30f45066`

---

## 1. Purpose

Allow Android users who set Kyllene (Herald) as their default digital assistant to start Kyllene's existing full-duplex voice conversation immediately in a **fresh chat** when invoking the system assistant gesture (e.g., holding the power button or swiping from a corner), without going through the assistant overlay/screenshot panel or manually navigating the app.

The existing assistant panel and screenshot workflow remain the default and stay available as the alternative mode.

---

## 2. User stories and required behavior

1. **Fresh voice conversation on assistant invocation**
   - With direct voice enabled and no voice call active, invoking the Android assistant opens Kyllene straight into a **new chat** on the active authenticated gateway and full Hermes profile (`AppViewModel.chatsProfile`), and starts the existing voice conversation automatically once connected and permitted.
   - It does **not** reopen the last viewed chat, the configured `callTargets` default call destination (which may be an old session or a bot's permanent chat), or any restricted assistant profile.
   - Follow-up questions during the call belong to that same new chat. Ending the call and invoking the assistant again starts another fresh chat. Prior transcripts remain in session history.
2. **Active-call reveal (no duplicate session or mic)**
   - If a voice chat or voice call is already active or connecting (`VoiceCallKeeper.holding` / `VoiceChats.on`), invoking the assistant brings that active call forward without creating a new chat, replacing its context, restarting audio, or acquiring a second microphone.
   - This check runs **before** fresh-session routing.
3. **Existing panel mode preserved**
   - Existing installations and missing/unknown persisted setting values default to the current `AssistantPanel` mode.
   - Panel mode's dictation, screenshot/assist capture, circling, and microphone-permission resume (`HeraldAssistService.EXTRA_RESUME`) remain unchanged.
4. **Lock-screen and App lock safety**
   - Starting a new voice conversation requires unlocking (device lock and Kyllene's `AppLock`).
   - Cancelling unlock (or leaving the app while locked) clears the pending fresh-voice launch so it never starts recording unexpectedly on a later unlock.
   - Once a voice call is established, locking the screen continues to follow the existing `VoiceCallService` / `VoiceCallKeeper` behavior, including End from the ongoing notification.
5. **Existing voice stack, controls, and approvals**
   - Reuses `ChatViewModel`, `ChatScreen`, `VoiceController` (GPT-Live / `LiveConversation` or existing continuous voice chat), and `VoiceCallService`.
   - No assistant greeting that forces waiting before speaking; reuses the existing Connecting/Listening indicators, interruption, mute, captions, End, and error presentation.
   - If the live/voice path cannot start (denied mic, offline/failed gateway, expired sign-in, unavailable transport), surfaces the existing clear error/notice and does not substitute one-shot dictation (`hermes://new-chat-voice`) or leave a delayed startup pending.
   - All existing tool/action approval prompts remain intact.

---

## 3. Non-goals

- No hotword / wake-phrase detection or standby listener.
- No raw power-key interception or OEM double-press remapping; uses Android's standard `VoiceInteractionService` / `VoiceInteractionSession` assist invocation.
- No new voice engine, gateway protocol, or restricted assistant profile.
- No changes to screenshot capture, automatic screenshot inclusion, or screenshot confirmation.
- No changes to `hermes://voice-chat` (`CallTarget` default-call resolution) or `hermes://new-chat-voice` (dictation).
- No desktop or Wear OS feature changes (desktop build stays green; setting is hidden on desktop).
- No dependency on unrelated open PRs (#661, #682).

---

## 4. Design

### 4.1 Setting and persistence

- Add an enum in `shared/core/.../settings/SettingsStore.kt`:
  ```kotlin
  enum class AssistantLaunch { Panel, VoiceChat }
  ```
- Add a `@PhoneOnly` field on `AppSettings`:
  ```kotlin
  @PhoneOnly
  val assistantLaunch: AssistantLaunch = AssistantLaunch.Panel,
  ```
  - `@PhoneOnly` ensures phone backups preserve it and desktop backups never reset it (`SettingsSection`).
  - Missing or unknown JSON values decode safely to `AssistantLaunch.Panel` (verify `HermesJson` coercion or provide a fallback serializer if needed).
- **Synchronous cold-start read on Android**: `SettingsStore` loads from `EncryptedKeyValueStore` asynchronously. Mirror `assistantLaunch` into `SharedPreferences("window")` (matching `KEY_DARK` and `KEY_APP_LOCK` in `HeraldActivity` / `HermesApplication`) so `HeraldAssistSession` can read the mode synchronously in `onPrepareShow`/`onShow` without flashing the panel or racing startup.
- **Settings UI (`SettingsScreen.kt`)**:
  - In the Voice section (`if (hasVoice && !isDesktop)`), add a `Field` with a `SegmentedControl` for `AssistantLaunch.Panel` vs `AssistantLaunch.VoiceChat`, matching `DictationEngine` and `VoicePause`.
  - Describe the setting in terms of the Android digital assistant invocation (not claiming raw power-button interception).
  - Add localized strings to all 7 `composeResources/values*` catalogues (`values`, `values-de`, `values-es`, `values-fr`, `values-hu`, `values-pt-rBR`, `values-zh-rCN`).

### 4.2 Entry policy and `HeraldAssistSession` handoff

- Extract a pure, unit-testable decision helper (e.g., `AssistantEntryPolicy`) taking:
  - `isResume: Boolean` (`HeraldAssistService.EXTRA_RESUME`)
  - `mode: AssistantLaunch`
  - `hasActiveCall: Boolean` (`VoiceCallKeeper.holding` or active in-app/phone voice session)
  and returning `ShowPanel`, `RevealActiveCall`, or `StartFreshVoiceChat`.
- In `HeraldAssistSession`:
  - Override `onPrepareShow(args, showFlags)`:
    - Decide action synchronously using the mirrored preference and active-call state.
    - For `RevealActiveCall` and `StartFreshVoiceChat`, call `setUiEnabled(false)` so Android does not draw or flash the assistant panel window.
    - For `ShowPanel`, call `setUiEnabled(true)` so existing panel mode and permission-resume (`EXTRA_RESUME`) behave identically.
  - In `onShow(args, showFlags)`:
    - For `ShowPanel`: existing path unchanged.
    - For `RevealActiveCall`: bring the active call UI forward (existing `PhoneCallActivity` if it owns the call, otherwise `HeraldActivity` with `FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP` and no fresh-voice extra), then `finish()` the assist session. Do not call `model.begin(...)` or `AppVisibility.assistantShown(true)`.
    - For `StartFreshVoiceChat`: set `HermesApplication.pendingAssistantFreshVoice = true`, launch `HeraldActivity` via `context.startActivity` (with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP` and `EXTRA_ASSISTANT_FRESH_VOICE = true`, falling back to `startAssistantActivity` if restricted), then `finish()` the assist session. Ignore `onHandleAssist` / `onHandleScreenshot` when panel mode is not active. `HeraldActivity` consumes the extra in `openLinkedChat` (or the in-process flag on `onResume` / unlock if Android brings the alias-launched `singleTask` activity forward without delivering `onNewIntent`).

### 4.3 Fresh-session routing and lifecycle guards

- **Distinct intent from `DraftStart.VoiceChat`**:
  - Add `DraftStart.FreshVoiceChat` in `shared/core/.../chat/ChatLinks.kt` and `ChatLinks.startFreshVoiceChat()` (with a unique launch nonce).
  - `DraftStart.VoiceChat` (`hermes://voice-chat`) continues to resolve `callTargets[gateway.url]` via `AppViewModel.openDefaultCall()`.
- **`HeraldActivity` & `AppLock` handling**:
  - In `HeraldActivity.openLinkedChat(intent)`: if `EXTRA_ASSISTANT_FRESH_VOICE` is set, remove the extra immediately (so configuration changes/recreation cannot replay it) and call `links.startFreshVoiceChat()` (unless a voice call is already active, in which case simply stay on the active call).
  - If `appLock.locked.value` is true, hold the intent only while the unlock prompt is active; clear a held fresh-voice intent on `AppLockGate` cancellation/error and on `onStop` (when `!isChangingConfigurations`) so a cancelled unlock never starts a call later.
  - If the device keyguard is locked when `StartFreshVoiceChat` arrives, require keyguard dismissal before starting the voice chat; cancel pending startup if dismissal is cancelled.
- **`AppViewModel` routing**:
  - When `links.pending` emits a `ChatLink` with `draft?.start == DraftStart.FreshVoiceChat`:
    - If a voice call is already active or connecting, do not replace the current chat or start a second call.
    - Otherwise, create a fresh `ChatTarget` with `newChatTarget(route.gateway, currentProfile())` (`storedSessionId = null`, `bot = null`, `draft = ComposeDraft(start = DraftStart.FreshVoiceChat)`), ignoring `callTargets`.
    - Extend `consumeCallNavigation(target)` so `DraftStart.FreshVoiceChat` closes drawers/sheets/settings once and brings the chat forward.
- **`ChatViewModel` & `ChatScreen` startup**:
  - In `ChatViewModel.open(target)`: trigger `startVoiceWhenConnected(target)` for `DraftStart.FreshVoiceChat` as well as `DraftStart.VoiceChat`.
  - Keep the existing `target.sameChatAs(target)` + `VOICE_CONNECT_WAIT_MS` + `shown` + `connectionState` guards so switching chat/profile/gateway, signing out, or leaving the app drops stale startup.
  - Emit a `ChatRequest` that starts the voice chat via `microphone.withMicrophone(...) { viewModel.startVoiceChat(ringback = false) }` so no ringback/greeting delays the user's first question, while preserving the existing permission prompt, error notice, and `VoiceController` / `VoiceCallService` ownership.

---

## 5. Failure and edge-case semantics

| Scenario | Expected behavior |
|---|---|
| Missing/unknown persisted `assistantLaunch` value | Defaults to `AssistantLaunch.Panel` |
| Rapid repeated assistant presses while Connecting | Guarded by active/connecting check + single launch consumption; one fresh chat, one socket, one mic owner |
| Rotation / activity recreation after launch | Intent extra removed on consumption; `consumeCallNavigation` runs once; active voice chat continues |
| Device locked or App lock active, then user cancels unlock | Pending fresh-voice intent cleared; no delayed microphone start |
| Microphone permission denied | Existing `chat_notice_voice_mic` notice shown; no panel bounce, no delayed start |
| Gateway offline / timeout / auth expired | Existing `ComposerNotice.CallNotStarted` or `Route.SignIn(SessionExpired)` flow; pending startup dropped |
| User switches gateway/profile/chat or signs out during startup | `sameChatAs` / route change cancels stale startup |
| End call or notification End | Releases `VoiceController` and `VoiceCallKeeper` / `VoiceCallService`; next assistant invocation starts a new fresh chat |

---

## 6. Verification plan

### Automated tests
- `SettingsStoreTest` / `SettingsBackupTest` / `SettingsRestoreTest`: default `Panel`, persistence, unknown-value fallback, `@PhoneOnly` backup/restore semantics.
- `StringCatalogueTest`: all new keys present with matching placeholders across all 7 locales.
- Entry policy unit tests: `Panel` default, `EXTRA_RESUME` always shows panel, `VoiceChat` with active call -> `RevealActiveCall`, `VoiceChat` without active call -> `StartFreshVoiceChat`.
- `ChatLinksTest` & `AppViewModelTest`: `FreshVoiceChat` ignores `callTargets` (saved session or bot), preserves active gateway and `chatsProfile`, does not duplicate during Connecting/active call, and does not replay after consumption.
- `ChatViewModelTest`: `FreshVoiceChat` starts once connected & visible, drops on chat/profile/gateway switch, timeout, failure, or leaving screen.
- Full CI command from `CONTRIBUTING.md` + `./gradlew :desktopApp:compileKotlinJvm`.

### Real-device / emulator acceptance (required before marking complete)
- Side-by-side `dev` build (`./gradlew :androidApp:assembleFullDev`, `.dev` applicationId) against a real Hermes gateway with Kyllene Dev set as the Android digital assistant.
- Verify: fresh chat from unrelated open chat, full-duplex interruption & follow-up, End + re-invoke creates second fresh chat while preserving history, cold start / warm start / rapid presses / rotation, locked start + cancelled unlock + established call lock continuation, mic permission prompt/denial, offline/expired failure, active-call reveal, and switching back to panel mode (plus 360 dp & light/dark theme checks on Settings).

---

## 7. Implementation and test status

- Specification: **Reviewed and updated**
- Implementation: **Complete on branch `assistant-direct-voice`**
- Automated tests: **Passed** (`:shared:core:testAndroidHostTest`, `:shared:designsystem:testAndroidHostTest`, `:shared:ui:testAndroidHostTest`, `:shared:wearlink:testAndroidHostTest`, `:androidApp:testFullDebugUnitTest`, `:androidApp:testFossDebugUnitTest`, `:wearApp:testDebugUnitTest`, `:desktopApp:compileKotlinJvm`)
- Builds & Lint: **Passed** (`:androidApp:assembleFullDebug`, `:androidApp:assembleFossDebug`, `:androidApp:assembleFullDev`, `:androidApp:assembleFossDev`, `:wearApp:assembleDebug`, `:androidApp:lintFullDebug`, `:androidApp:lintFossDebug`, `:wearApp:lintDebug`)
- Side-by-side dev APK: `androidApp/build/outputs/apk/full/dev/androidApp-full-dev.apk` (`dev.herald.android.dev`, `0.22.0-dev`)
- Real-device acceptance: **Verified on Android phone** with `dev.herald.android.dev` (`0.22.0-dev`) set as the default digital assistant against a live Hermes gateway (long-press power button opens a fresh chat and starts full-duplex voice). Full edge-case matrix (360 dp light/dark Settings screenshots, lock-screen/App lock cancel, offline/expired failure) should be attached to the PR description per `CONTRIBUTING.md`.
