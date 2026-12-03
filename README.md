# Cortex

Your own offline AI app for Android. It runs a Google offline model
(.litertlm, for example a Gemma build) fully on the phone with
LiteRT-LM — no account, no ads, no analytics, and the app itself
downloads nothing.

- Pure black theme (#000000) with white text throughout.
- English-only UI.
- Chat with clear-chat. Replies are generated on-device and shown
  when complete.
- No model is bundled in the APK, so the app stays small.

## Adding a model

1. Download a Google offline model file (.litertlm) yourself, for
   example from Google AI Edge Gallery, and keep it on the phone.
2. Open Cortex and tap **Add model** in the middle of the screen.
3. Pick the .litertlm file in the phone's file picker. Cortex copies
   it into its own storage (progress is shown), then loads it.
4. When the status says "Model ready — fully offline", just chat.

Settings shows the current model name and size, and has
**Add / change model** (adding a new model deletes the old one) and
**Delete model**. It also shows a short **Last generation**
diagnostic status (stage, model name/size, prompt/reply lengths and
output chunk count only — never prompt or reply content).

## Building (GitHub Actions)

Push to `main`, then download the `moon-ai-apk` artifact from the
Actions tab.

No Gradle wrapper is included on purpose: the workflow installs
Gradle 8.7 itself (same as the Moon-Chat project).
