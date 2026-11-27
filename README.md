# ClaudeBot

A small Arduino robot with Claude as its brain and a phone as its face, eyes, ears and voice.

- `app/` – Android app for the phone on the robot (face, voice, listening, camera, Bluetooth to the robot, Wi-Fi to the laptop brain).
- Every push to `main` builds a new APK on GitHub Actions and publishes it as a Release. The app checks Releases and offers an in-app update.

## Install
Open the latest release on your phone, download `ClaudeBot-vN.apk`, and install it (allow "Install unknown apps" for your browser once).

## Phone ↔ laptop protocol (JSON over WebSocket, port 8765)
Phone → laptop: `hello`, `status`, `heard {text, lang}`, `spoken`, `touch`, `idle`, `robot {line}`, `photo {id, jpeg|error}`
Laptop → phone: `say {text, lang?, emotion?}`, `face {emotion}`, `robot {cmd}`, `photo {id}`, `listen {enabled, lang}`, `voice {pitch, rate}`, `chirp {kind}`, `stop_speaking`

Emotions: neutral, happy, excited, curious, thinking, love, sleepy, sad, confused, surprised, angry.
