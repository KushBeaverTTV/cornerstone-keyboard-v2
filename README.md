# Cornerstone Keyboard v2

Clean-room Android keyboard built from scratch in Kotlin + Jetpack Compose with zero FUTO or AOSP LatinIME code.

## Finished Features

- **Phone-first clarity & typing:** raw multi-touch rolling input (zero dropped keys during fast thumb typing), smart dictionary-aware key-hit boosting, QWERTY/Dvorak/Colemak, 7 languages (English, Spanish, French AZERTY, German QWERTZ, Portuguese, Italian, Russian Cyrillic) with Globe key & Spacebar-hold switching, dedicated optional number row, long-press hints/accents, Symbols 1/2, Number/Phone pads, URL/Email rows, resizable height & bottom cushion, and all 5 layout modes (**Full, One-Handed Left, One-Handed Right, Split, Floating**).
- **Predictions, autocorrect & clean-room swipe:** 30,000-word MIT English frequency dictionary, spatial Damerau-Levenshtein autocorrect + 1-tap Backspace undo, contractions, bigram next-word prediction, personal dictionary, word blacklist, and a pure-Kotlin glide/swipe decoder with live trail rendering.
- **External Wispr Flow with explicit ownership:** tapping **Flow** uses a verified custom intent when configured, otherwise Wispr's exported `wispr-flow://open` bubble link (verified on Wispr 2.9.1) when Wispr accessibility is enabled; if that permission is off or the link is unavailable, Cornerstone opens Wispr setup/app launch without claiming the bubble is ready. Wispr may show its home screen first: go back to the text field and tap the **Flow Bubble** to start; use its Cancel/Done controls to stop. Cornerstone clearly preserves external ownership rather than claiming an unverified instant recording state. An optional, default-off **legacy Accessibility bubble tap** never uses stale coordinates or targets the full-width dismiss bar. Repeat taps are debounced, private fields block every dictation backend, and failures offer an explicit Android Voice fallback. Long-press the right button anytime to switch between **Wispr Flow**, **PC Quality Dictation** (auto-paired to `cornerstone-android-bridge` `:8787` with `/v1/profile` vocabulary & replacement sync), **Android Voice**, or **System Voice**.
- **Automatic phone theming:** defaults to **Auto (Phone Theme)**—follows Material You / Monet colors (Android 12+) or wallpaper colors (Android 8.1–11) and light/dark mode live without restarting, plus Phone AMOLED, Cornerstone Night (`#000000` / `#FFFF00` / `#FFFFFF`), and High Contrast overrides.
- **Live auto-connected Agent Hub:** runs `hub-bridge/keyboard_hub.py` (`cornerstone-keyboard-hub.service` on `:8899`) wired directly into **Kaori (Hermes)**, **Jarvis (Cornerstone PC + live vitals)**, **Claude**, **Codex**, and **Quick Polish (local Qwen 4 / Haiku)**. Auto-connect probes USB (`127.0.0.1:8899`) and Tailscale automatically with zero manual typing. Includes persistent threads, draft actions, whole-field toggle, Ask by Voice, IME-native follow-up typing, custom agents (Bearer token never leaks to foreign URLs), and full Cornerstone AI Fix guardrails (preserves negation, profanity, digits, and product glossary, with offline fallback).
- **Complete daily-driver tool suite:** API 30+ Inline Autofill bar (password managers & OTPs), Emoji + Skin Tones + Kaomoji + Symbols picker with IME-native search, Clipboard history with pins & sensitive/password filtering, Text Edit pad, Text Expansion snippets, Device Controls (volume, media, flashlight, brightness), GIF picker (GIPHY / Klipy), customizable action strip, incognito/password guards, and secret-free JSON Settings Backup & Restore.

## Build & Install to Phone

```bash
./install-to-phone.sh
```

That syncs your live PC Agent Hub & Dictation tokens into gitignored `local.properties`, runs all unit tests, builds the optimised `app/build/outputs/apk/release/app-release.apk` (same signing key, so it updates in place and keeps settings), installs over ADB, and sets up USB `adb reverse` for ports `8899` and `8787`.

## Feel, and how it stays smooth

- **Never read the editor per letter.** Each `InputConnection` read blocks on the app being typed in. `SuggestionAnchor` avoids reads while a word is being composed; `TextBeforeCache` shares one read per key press. Swipe commits still use full `EditorSnapshot` checks.
- **Two drawing layers.** Keys at rest are recorded once; only moving keys, bubbles and the swipe ribbon redraw (`KeyMotion`, `TypingMomentum`, `SwipeRibbon`). A key press must recompose nothing, and `KeyboardSurfaceRenderTest` fails if it does.
- **Pictures without a phone:** that test draws the real keyboard into `app/build/keyboard-shots/`.
- **Key sounds** are synthesized by `tools/build_key_sounds.py`.
- **PC clipboard:** `GET/POST /clip` on the hub, token required, only ever called from a tap. Text a password manager marks secret is refused. Hub tests: `python3 hub-bridge/tests/test_hub.py`.
- The optimised build is not debuggable, so `run-as` cannot read its files. Install the debug build over it when that is needed; settings carry over both ways.
