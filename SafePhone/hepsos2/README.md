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

## Turning location on by itself
Android only allows this with one of two one-time setups (run from a PC with USB debugging on):
- Easiest: `adb shell pm grant com.example.helpsos android.permission.WRITE_SECURE_SETTINGS`
- Or make the app device owner (see step 5), which also does it on Android 11+.
After either, `help-locate` switches location on if it was off. The checklist row "Can turn location on by itself" shows ✅ when ready.

## Limits
- Android does not let apps turn mobile data on, lock individual apps, or read WhatsApp/Telegram messages.
- Without device owner it can only lock the screen (no new password).
- SMS sender IDs can be spoofed, hence the PIN. Keep the PIN private.
- Test `help-locate` first. Do **not** test `help-reset` on a phone you care about.
- Use only on devices you own. Keep Google Find Hub enabled as a backup.

## License
MIT

## Trusted numbers
Add them inside the app: type a number or pick a contact (Trusted numbers section). Numbers can also be baked in at build time via `TRUSTED=` in `secrets.properties`. Matching uses the last 10 digits, so `+91 98765 43210` and `098765 43210` are the same person.

## Build troubleshooting
- The GitHub Action builds with Gradle 8.7, JDK 17, Android SDK 34, so no wrapper file is needed. Download the APK from the finished run's **Artifacts**.
- APKs built on GitHub use placeholder secrets (PIN `123456`). The numbers you add in the app work either way, but for your own PIN build locally with your `secrets.properties`.
- If the Action fails, open the failed step and send me the red error lines.

## Custom lock (in the app)
The **Custom lock** section lets you set your own command PIN and your own lock-screen password on the phone itself. They are stored privately on the device and never in git, so the placeholder PIN `123456` in the repo is irrelevant once you set yours. Until you save your own, the placeholders from the build are used.

## Works with the app closed? (one-SMS trigger)
The SMS receiver is registered in the manifest, so Android wakes the app for one incoming SMS even if it is closed or the phone is asleep. For that to work:
1. Open the app **once** after installing, and never "Force stop" it (that disables the receiver until you open it again).
2. All rows in the checklist are ✅, especially SMS, "Location: Allow all the time", Device admin and Battery: no restrictions.
3. Send the command as a normal **SMS** from a trusted number. RCS / "chat features" messages are not delivered to apps as SMS.
4. Xiaomi / Oppo / Vivo / Samsung: also allow Autostart and set battery to "Unrestricted" for Help SOS.
5. The lock happens first and does not depend on location, so the phone locks even if tracking is blocked. Check the in-app Log if something didn't happen.

## Feature status
| Feature | Status |
|---|---|
| Trigger by SMS code word + PIN | Done |
| Lock screen | Done (needs Device admin) |
| Set new lock password | Done, needs device owner (adb) |
| Location SMS every 5 s with Maps link | Done |
| Turn location on if off | Done, after one adb command (see above) |
| Force Wi-Fi on, block airplane mode | Device owner only |
| Mobile data on | Not possible for apps |
| Lock every individual app | Not possible; whole-device lock instead |
| Factory reset | Done (`help-reset`) |
| Trusted numbers (type or pick contact) | Done |
| Custom PIN + lock password in app | Done |
| Database live map | Built, switched off |
