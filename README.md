# AI Phone Caller（AI代打電話）

讓AI用手機自己的門號撥打與接聽電話的Android App。使用自己的OpenAI或Google API金鑰，通話時不需要電腦。

An Android app in which an AI places and answers real phone calls over the phone's own number, using your own OpenAI Realtime or Google Live API key. No PC is needed during a call. The app's interface is in Traditional Chinese.

> **Experimental.** Built for and tried on one phone only: a Galaxy S22 Ultra with Android 16 (One UI 8), not rooted. Other phones may not work. Several paths, among them calls in some other apps and the Google service, have not been tried in real calls.

## What it does

- Places calls for a task that you describe, and gives a summary with doubtful points marked.
- Answers calls after a time that you choose, or all of them; can hand an urgent caller over to you.
- Can answer LINE, Messenger and WhatsApp voice calls, and take over a call that you place yourself in one of these apps.
- Records calls that the AI has answered, after telling the caller. Recordings and transcripts are kept encrypted on the phone for 30 days.
- Lets approved assistants ask for a call over MCP, through Tailscale Funnel. You allow each call on the phone.

## How it works

| Folder | What it is |
|---|---|
| `core/` | Rust: connection to the AI service, course of a conversation, which call may be ended, sound |
| `android/` | The app in Java: screens, foreground service, key storage, and the helper that runs through [Shizuku](https://shizuku.rikka.app/) |
| `tunnel/` | Go: makes the phone reachable for assistants through Tailscale Funnel |
| `phone-probe/`, `prompts/` | An earlier experiment and a prompt for trying things out, kept for reference |

The sound of a cellular call can only be reached with the identity of the adb shell. A small helper process gets it through Shizuku, which needs USB or wireless debugging.

## Building

The scripts are for Windows and contain fixed paths. Change these to your own first:

- `core/build.cmd`: Rust and the Android NDK
- `android/build.cmd`: JDK, Android SDK and Gradle 8.14.7
- `tunnel/env.sh`: Go and the NDK; `tunnel/build.sh`: the Go folder
- `android/phone.sh`: adb and the model of your phone
- `android/app/build.gradle`: Git Bash

```
core\build.cmd test --lib --test service
android\build.cmd :app:assembleRelease
```

The release build is signed with your local debug key. The API key is typed into the app and stored encrypted; never put one into the source.

## Before you use it

Calls cost money and reach real people. Laws on recording calls, on personal data and on automated calls differ from place to place; following them is up to you. The privacy texts in the app were written for one user in Taiwan and have to be changed for your own use. Debugging and a helper with shell rights lower the security of a phone.

This project is not affiliated with OpenAI, Google, Anthropic, Tailscale, Shizuku, LINE, Meta or Samsung.

## License

[MIT](LICENSE)
