# Help SOS

Emergency anti-loss app for **your own Android phone**. Text a code word from a trusted number and the phone locks and reports its location.

| SMS command | Action |
|---|---|
| `help-locate <PIN>` | Lock the phone and start location reporting |
| `help-stop <PIN>` | Stop reporting |
| `help-reset <PIN>` | Factory reset (**irreversible**) |

- **Now:** the position is texted to the sender every 5 s (Maps link + coordinates). The Firebase connector exists in `Sinks.kt` but is switched off (`Config.USE_DATABASE = false`).

## Setup
1. `cp secrets.properties.example secrets.properties` and fill in your numbers, PIN, lock password, Firebase URL and key. This file is gitignored: never commit it.
2. Firebase: create a Realtime Database and set these rules (replace `YOUR_KEY` with your `DB_KEY`):
   ```json
   {"rules":{".read":false,".write":false,"loc":{"$k":{".read":"$k==='YOUR_KEY'",".write":"$k==='YOUR_KEY'"}}}}
   ```
3. Open the project in Android Studio (it creates the Gradle wrapper) and install on the phone, or push to GitHub and download the APK from the Actions run.
4. Open the app, grant permissions, enable Device Admin, set location to "Allow all the time", and disable battery optimization.
5. Optional but recommended, from a PC: `adb shell dpm set-device-owner com.example.helpsos/.AdminReceiver` (phone must have no accounts). Needed for setting a new password, forcing GPS/Wi-Fi on and blocking airplane mode.
6. Open `viewer/index.html` in a browser; it asks for the DB URL and key once and stores them locally.

## Limits
- Android does not let apps turn mobile data on, lock individual apps, or read WhatsApp/Telegram messages.
- Without device owner it can only lock the screen (no new password).
- SMS sender IDs can be spoofed, hence the PIN. Keep the PIN private.
- Test `help-locate` first. Do **not** test `help-reset` on a phone you care about.
- Use only on devices you own. Keep Google Find Hub enabled as a backup.

## License
MIT
