# Voice Control & On-Device HTTPS Guide

Swonal supports **two independent ways** to control your Tonal by voice — directly on the Tonal wall screen (100% offline, no HTTPS required) and from your phone's Companion browser (via on-device HTTPS `:53443`).

---

## 1. On-Device Kiosk Voice (Offline Vosk — No HTTPS Needed)

Because stock Tonal V1 tablets run AOSP Android 6.0 without Google Play Services, standard Android cloud speech recognition is unavailable. Swonal solves this by bundling **Vosk offline speech-to-text** directly inside the Kiosk app over Android `AudioRecord` (16 kHz PCM).

### How to Use It
1. On the Tonal screen, tap the **Voice** pill next to the **Device Volume** bar at the bottom of the screen.
2. Grant the **Microphone** permission when prompted (one-time).
3. On your **first tap only**, Swonal copies the **bundled** English acoustic model (`vosk-model-small-en-us-0.15`, packaged inside the APK) into private app storage in ~1–2 seconds. The button briefly shows `...` and a *"Preparing bundled offline voice model..."* message appears.
4. Once ready, the **Voice** button lights up with a microphone icon and continuously listens **100% offline** — zero internet, zero Google services, and no HTTPS needed.
5. Speak a command (for example, *"weight off"*, *"add 5 pounds"*, *"skip rest"*). When Voice recognizes a sentence, it shows it briefly in a *"Voice: …"* toast and then handles it as follows:
   - **Weight off.** If the sentence contains *"weight off"*, *"turn weight off"*, *"turn off weight"*, *"load off"*, *"stop weight"*, *"kill weight"*, *"disable weight"*, *"rack weight"*, *"rack it"*, *"drop load"* or *"emergency stop"* anywhere (for example *"next set, rack it"*), the kiosk sends the same release request as the dial's **WEIGHT OFF** as soon as Voice has recognized the sentence, and the rest of that sentence is not sent to the coach. Once Voice is on, this keeps working after the kiosk locks and when no lifter is active. Typed in the coach dialog, these phrases do the same. The kiosk shows *"Weight release requested."* This is not a confirmation. The dial reports the motor's state only once telemetry from the motor arrives; before the first telemetry frame it reads off by default, so it is not a sign the motor let go.
   - **Anything else goes to the AI Coach as a question**, but only while the kiosk is unlocked and a lifter is active; otherwise it is ignored with no reply. With a cloud provider set up (OpenAI, Anthropic or Gemini), what Voice heard is sent to that provider over the internet; with Ollama, to your Ollama server. If what you said asks for a weight step (*"add 5 pounds"*, *"drop 5 pounds"*; a step over 20 lb is cut to 20 lb, and the built-in coach's reply says so), a weight (*"set weight to 45 pounds"*, kept inside what the dial allows in the current mode: Eccentric at +25% tops out at 160 lb) or to skip rest (*"skip rest"*, *"next set"*), a button to apply it appears in the coach row (when the row shows: see the next point), labeled in your weight unit; nothing changes until you tap it. A weight step or weight applies only while the weight is off: tapped while the weight is on, it shows *"Disengage weight before applying Coach load change"* (or, while the motor software isn't answering and its last report read the weight on, *"Can't reach the motor. Try again."*: the dial then shows "--" and STATUS UNKNOWN, and turning the weight off can't be confirmed) and the suggestion stays in the coach row, to tap once the weight reads off (while the motor software isn't answering, once its reports are back and read the weight off). If the dial can no longer send it as shown (the mode or the range changed since, or a step would pass the top or bottom of the range), a tap sends nothing and asks you to ask the Coach again. A weight step tapped just as a motor report changes the dial's weight sends nothing and says *"The weight changed as you tapped. Tap again to step from it."*; the button stays, and the next tap steps from the dial as it is then (a weight set from another device or a routine step in that same instant isn't caught this way). If the link to the motor has just dropped, or the motor reports its board link down, the tap says *"Can't reach the motor. Try again."* and the suggestion stays; only a weight step tapped while the board link is down, for the lifter the kiosk itself has active, is held instead (one for a lifter picked on another device in server sync says it can't reach the motor and stays, as a weight does), and goes out once the link is back with the weight off (after the set shown is logged, if the board counted reps on it: reps only added by hand don't hold it back), if the kiosk is unlocked then and no newer load or lifter change on the kiosk has replaced it (a lifter picked on another device in server sync changes only the screen, and doesn't drop it). A weight or step that did go out for the lifter the kiosk has active, but that the motor then refused (say its board link dropped), is held the same way, for that lifter; when it goes out, it is fitted to the range then, and sent in Standard if experimental modes were turned off meanwhile. Another lifter becoming active (a switch, a Work-In rotation) removes it, and a tap on it for another lifter sends nothing; the one exception is a Work-In rotation in the instant between a tap's lifter check and its send, which can still send the previous lifter's load once. A load for a lifter picked on another device in server sync that the motor refuses after it went out is held without a lifter: a lifter switch on the kiosk doesn't remove it (a newer load does), and it still goes out only with the weight off. Other commands, such as *"weight on"*, *"next exercise"*, *"complete set"* or a mode change, are not carried out: the built-in coach's reply, in the coach row when it shows, names the control to tap instead (for example *"Tap Next to move on."*); for the weight, it names the label the dial must show under its number first, as a tap on it does different things (*"When the kiosk's dial reads TARGET under the number, tap it away from the number to engage."*: with the weight off the dial reads TARGET, and a tap on the number opens the keypad instead; with the weight on it reads APPLIED; with no status shown it reads STATUS UNKNOWN, and any tap turns the weight off). A cloud or Ollama coach writes its own reply, which may still read as if something was done; only the button acts.
   - **Where replies and suggestions appear.** The coach row on the main screen holds the reply, the suggestion button and **Ask Coach**, the only way to open the coach dialog. The row shows only when the saved settings in **Settings (⚙️) → Application Settings → AI Coach** have a provider other than the built-in local coach, an API key, or a custom base URL. With the default built-in local coach the row is hidden, so a spoken question shows only its *"Voice: …"* toast, with no reply, suggestion or coach dialog. Weight off still works and still shows its message.
   - **Coach playback.** While the coach dialog is open and sound isn't muted, it reads each new reply aloud, saying *"motor off"* in place of each listed weight-off phrase that appears as separate words. Voice keeps listening during playback and may pick up the reply itself: each sentence it hears goes to the coach as a new question, which replaces the reply and any suggestion on screen and may be read aloud in turn. Speech that only sounds like a listed phrase (a near-homophone such as *"racket"*, or a reply's *"bodyweight off"*, which playback says as written and Voice may hear as *"body weight off"*) may be heard as one and request a release. None of this adds load or engages the weight: a weight step still needs your tap and applies only while the weight is off. To avoid it, turn Voice off, or close the dialog and turn on Sound Mute (the sound button next to the music controls; it shows a crossed-out speaker when on). Closing the dialog stops a reply being read; with Sound Mute on, the dialog reads no new replies. Device Volume does not stop playback: if it is at zero, the dialog raises it before speaking. The reply on screen is never rewritten.
6. Tap **Voice** again to stop listening.

> [!TIP]
> You can use either the Tonal tablet's built-in microphone or a paired Bluetooth headset/AirPods connected directly to the Tonal.

---

## 2. Phone Companion Voice over On-Device HTTPS (`:53443`)

Mobile browsers (Safari on iOS and Chrome on Android) enforce a **Secure Context** rule: they **block microphone access and Web Speech Recognition** on plain `http://192.168.x.x` LAN addresses.

To let you use the **Mic** toggle in the Phone Companion (great for wearing AirPods paired to your phone while lifting!) **without** setting up a reverse proxy or separate server, Swonal includes an opt-in **On-Device HTTPS server** on port **`53443`**.

### How On-Device HTTPS Works
- When enabled, the Tonal tablet generates a **device-local RSA-2048 Root CA** and a server certificate containing your Tonal's LAN IP address(es) + `127.0.0.1` + `localhost` in its Subject Alternative Names (SAN).
- The private keys never leave the Tonal's app-private storage (`filesDir/tls/`: `swonal-local-ca.p12` for the Root CA, `swonal-local-https.p12` for the server certificate).
- Your existing HTTP Companion stays running on **`http://<TONAL_IP>:53013/companion`**, while the encrypted HTTPS Companion runs side-by-side on **`https://<TONAL_IP>:53443/companion`** (with `wss://` WebSockets).
- The public Root CA certificate is served over HTTP at **`http://<TONAL_IP>:53013/api/tls/ca.crt`** so your phone can download and trust it once.

### Step-by-Step Setup

#### Step 1: Enable On-Device HTTPS on the Tonal
1. On the Tonal Kiosk, tap **Settings (⚙️) → Application Settings → Network / System**.
2. Tap **Enable On-Device HTTPS (:53443)**.
3. Note the two URLs displayed in the status card:
   - **Root CA Cert:** `http://<TONAL_IP>:53013/api/tls/ca.crt`
   - **Companion TLS:** `https://<TONAL_IP>:53443/companion`

#### Step 2: Trust the Local Root CA on Your Phone (One-Time)

**iPhone / iPad (iOS / iPadOS):**
1. Open **Safari** and visit `http://<TONAL_IP>:53013/api/tls/ca.crt`.
2. Tap **Allow** to download the configuration profile (`Swonal Local Root CA`).
3. Open **Settings → General → VPN & Device Management** (or **Profile Downloaded** at the top of Settings) → tap **Swonal Local Root CA** → tap **Install**.
4. **Crucial iOS step:** Go to **Settings → General → About → Certificate Trust Settings** and toggle **ON** full trust for **Swonal Local Root CA**.

**Android Phone:**
1. Open Chrome and visit `http://<TONAL_IP>:53013/api/tls/ca.crt` to download `swonal-local-ca.crt`.
2. Open **Settings → Security & privacy → More security settings → Encryption & credentials → Install a certificate → CA certificate** (exact path varies slightly by manufacturer).
3. Tap **Install anyway** and select the downloaded `swonal-local-ca.crt`.

#### Step 3: Open Companion over HTTPS & Use Voice
1. On your phone, open **`https://<TONAL_IP>:53443/companion`**.
   - You should see a padlock icon with no certificate warning.
2. Tap the **Microphone** button in the Companion header and allow microphone access.
3. Speak commands through your phone or AirPods — the phone browser transcribes speech via the Web Speech API and sends the command over encrypted HTTPS/WSS to the Tonal's AI Coach engine, which executes weight, mode, and exercise changes in real time.

> [!NOTE]
> You trust the Root CA once. The Tonal keeps the same Root CA across restarts and only re-issues the server certificate it signs: when the Tonal's LAN IP changes (e.g. a DHCP lease change; checked once a minute) or the server certificate nears the end of its 825-day life. Neither needs anything on your phone. The Root CA itself lasts 10 years; about 30 days before it ends the Tonal makes a new one, and you trust that once more (same download and trust steps as above). A static DHCP reservation for your Tonal is still handy so the Companion address never changes.
>
> The Tonal's clock reads a date around 2009 after a power cycle until it reaches the internet, and Wi-Fi may not have an address yet when the kiosk starts. On-device HTTPS waits up to 90 seconds for both, and never judges or dates a certificate by an unset clock. (Builds up to v2.31.0 made a new, already-expired Root CA at boot in this case, see [#294](https://github.com/brombomb/swonal-ui/issues/294); after updating, install the Root CA on your phone once more.)

---

## 3. Supported Voice Commands

Both the **On-Device Vosk** mic and the **Phone Companion HTTPS** mic route through the same local command parser + optional BYOK LLM coach:

| Category | Example Spoken Commands |
|---|---|
| **Weight Adjustment** | *"Add 5 pounds"*, *"Increase weight by ten"*, *"Drop 5 pounds"*, *"Set weight to 45 pounds"* |
| **Weight Engage / Safety** | *"Weight on"*, *"Engage weight"*, *"Weight off"*, *"Rack weight"* |
| **Dynamic Modes** | *"Switch to chains mode"*, *"Eccentric mode"*, *"Spotter mode"*, *"Burnout mode"*, *"Standard mode"* |
| **Workout Navigation** | *"Next exercise"*, *"Previous exercise"*, *"Switch to Barbell Bicep Curl"*, *"Skip rest"*, *"Complete set"* |
| **Coaching Questions** | *"How did my last set look?"*, *"Suggest a weight for bench press"* *(uses local heuristics or your configured BYOK LLM)* |

On the Tonal's **On-Device Vosk** mic, only the weight-off phrases act directly; a weight step (*"Add 5 pounds"*, *"Drop 5 pounds"*), a weight (*"Set weight to 45 pounds"*) or *"Skip rest"* shows a button you tap to apply in the coach row (which shows only once an AI Coach provider other than the built-in local coach, an API key or a base URL is saved; see §1, step 5), and the other commands, *"Weight on"* included, are not carried out; the built-in coach's reply in that row names the control to tap (see §1, step 5).

---

## 4. Troubleshooting

- **On-device Voice stays on `...`:** The model ships inside the APK and is copied in ~1–2 seconds. The kiosk downloads the ~40 MB Vosk model once from `alphacephei.com` instead (the message says *"Downloading offline voice model"*) only if the APK was built without it, or if the copied files hold no model; for that, the Tonal needs Wi-Fi internet access. After it finishes once, it works 100% offline.
- **Phone Companion mic says "Microphone requires HTTPS":** Make sure you opened `https://<TONAL_IP>:53443/companion` (not `http://...:53013/companion`) and completed the CA trust step (especially iOS **Certificate Trust Settings**).
- **HTTPS page shows a certificate warning on iOS:** Confirm you toggled **ON** trust under **Settings → General → About → Certificate Trust Settings** after installing the profile.
- **HTTPS worked, then broke after the Tonal restarted (v2.31.0 or older):** the kiosk replaced the Root CA at boot ([#294](https://github.com/brombomb/swonal-ui/issues/294)). Update the kiosk, remove the old **Swonal Local Root CA** from your phone, then download and trust `http://<TONAL_IP>:53013/api/tls/ca.crt` again. From then on it survives restarts.
- **HTTPS broke after rolling the kiosk back to v2.31.0 or older:** older builds don't read the Root CA this version keeps, so they make a new one on their next HTTPS start. Treat it like a first setup: remove the **Swonal Local Root CA** your phone trusts now, download and trust `http://<TONAL_IP>:53013/api/tls/ca.crt` from the rolled-back kiosk, and check that `https://<TONAL_IP>:53443/companion` loads. Updating again later means one more re-trust.
