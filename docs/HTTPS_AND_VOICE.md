# Voice Control & On-Device HTTPS Guide

Swonal supports **two independent ways** to control your Tonal by voice — directly on the Tonal wall screen (100% offline, no HTTPS required) and from your phone's Companion browser (via on-device HTTPS `:53443`).

---

## 1. On-Device Kiosk Voice (Offline Vosk — No HTTPS Needed)

Because stock Tonal V1 tablets run AOSP Android 6.0 without Google Play Services, standard Android cloud speech recognition is unavailable. Swonal solves this by bundling **Vosk offline speech-to-text** directly inside the Kiosk app over Android `AudioRecord` (16 kHz PCM).

### How to Use It
1. On the Tonal screen, tap the **Voice** pill next to the **Device Volume** bar at the bottom of the screen.
2. Grant the **Microphone** permission when prompted (one-time).
3. On your **first tap only**, Swonal copies the **bundled** English acoustic model (`vosk-model-small-en-us-0.15`, packaged inside the APK) into private app storage in ~1–2 seconds. The button briefly shows `Loading...`.
4. Once ready, the button turns red (`Voice On`) and continuously listens **100% offline** — zero internet, zero Google services, and no HTTPS needed.
5. Speak a command (for example, *"weight off"*, *"add 5 pounds"*, *"skip rest"*). When Voice recognizes a sentence, it shows it briefly in a *"Voice: …"* toast and then handles it as follows:
   - **Weight off.** If the sentence contains *"weight off"*, *"turn weight off"*, *"turn off weight"*, *"load off"*, *"stop weight"*, *"kill weight"*, *"disable weight"*, *"rack weight"*, *"rack it"*, *"drop load"* or *"emergency stop"* anywhere (for example *"next set, rack it"*), the kiosk sends the same release request as the dial's **WEIGHT OFF** as soon as Voice has recognized the sentence, and the rest of that sentence is not sent to the coach. Once Voice is on, this keeps working after the kiosk locks and when no lifter is active. Typed in the coach dialog, these phrases do the same. The kiosk shows *"Weight release requested."* This is not a confirmation. The dial reports the motor's state only once telemetry from the motor arrives; before the first telemetry frame it reads off by default, so it is not a sign the motor let go.
   - **Anything else goes to the AI Coach as a question**, but only while the kiosk is unlocked and a lifter is active; otherwise it is ignored with no reply. With a cloud provider set up (OpenAI, Anthropic or Gemini), what Voice heard is sent to that provider over the internet; with Ollama, to your Ollama server. If what you said asks for a weight step (*"add 5 pounds"*, *"drop 5 pounds"*; steps over 20 lb are cut to 20 lb) or to skip rest (*"skip rest"*, *"next set"*), a button to apply it appears; nothing changes until you tap it. A weight step applies only while the weight is off: tapped while the weight is on, it shows *"Disengage weight before applying Coach load change"* and the button goes away. Other commands, such as *"weight on"*, *"next exercise"* or a mode change, only get a coach reply, even when the reply reads as if it was done.
   - **Where replies and suggestions appear.** The coach row on the main screen holds the reply, the suggestion button and **Ask Coach**, the only way to open the coach dialog. The row shows only when the saved settings in **Settings (⚙️) → Application Settings → AI Coach** have a provider other than the built-in local coach, an API key, or a custom base URL. If it doesn't appear right after saving, restart the kiosk app. With the default built-in local coach the row is hidden, so a spoken question shows only its *"Voice: …"* toast, with no reply, suggestion or coach dialog. Weight off still works and still shows its message.
   - **Coach playback.** While the coach dialog is open and sound isn't muted, it reads each new reply aloud, saying *"motor off"* in place of each listed weight-off phrase that appears as separate words. Voice keeps listening during playback and may pick up the reply itself: each sentence it hears goes to the coach as a new question, which replaces the reply and any suggestion on screen and may be read aloud in turn. Speech that only sounds like a listed phrase (a near-homophone such as *"racket"*, or a phrase inside a longer word such as *"bodyweight off"*) may be heard as one and request a release. None of this adds load or engages the weight: a weight step still needs your tap and applies only while the weight is off. To avoid it, turn Voice off, or turn on Sound Mute (the sound button next to the music controls; it shows a crossed-out speaker when on) before the next reply. Sound Mute stops replies that arrive after it is on; a reply already playing finishes. Device Volume does not stop playback: if it is at zero, the dialog raises it before speaking. The reply on screen is never rewritten.
6. Tap **Voice On** again to stop listening.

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
3. Speak commands through your phone or AirPods. The phone browser transcribes speech with the Web Speech API, and the Companion sends what it heard to the Tonal over encrypted HTTPS/WSS once you pause (about a second). A weight-off phrase (*"weight off"*, *"rack it"*, …), even inside a longer phrase and with no lifter active, sends a weight off right then. *"Weight on"* and *"toggle weight"* are not offered as a button: the reply asks you to hold or double-tap the weight button. Any other command (a weight change, a mode, an exercise, *"skip rest"*, *"complete set"*) shows an **Apply** button under Voice Control and changes nothing until you tap it, because the phone may also hear the Tonal's own speech. A weight or mode change tapped while the weight is on shows *"Disengage weight before applying Coach load change"* and the button stays. A weight is offered as the dial sends it in the current mode (in Eccentric at +25%, *"set weight to 180"* offers 160 lb), and a mode change that lowers the current weight to fit the new mode names the weight it sends (at 180 lb, *"eccentric mode"* offers *"Switch to Eccentric Mode, 160 lb"*). A weight, step or mode change the dial can no longer send as shown when you tap (the mode or its percentage changed since, a step would pass what the dial allows: 5–200 lb, less in a mode that adds load, or the weight changed so that a mode change would send a weight its button didn't name) sends nothing: the reply says what the dial allows, or that the weight changed, and you can ask again. With a lifter active, everything it acts on except a weight-off phrase also goes to the AI Coach (the coach provider set in Settings, which may be a cloud service), including commands the Companion reads itself, whose coach answer is ignored (Swonal itself stores none of it). Anything the Companion doesn't read as a command is a question: the coach's reply is shown and read aloud, unless the coach finds a command in it: that command is handled the same way (a weight off it suggests is sent at once). With no lifter active, only a weight off is acted on, and anything else is ignored. When the Companion reads a reply aloud, it says *"motor off"* in place of a weight-off phrase. A *"complete set"*, *"next exercise"* or *"skip rest"* is offered only for the set (or rest) it was heard in: if the set is logged, the workout moves on or the rest timer changes once you start speaking, it is not offered (the reply says *"The workout changed since. Say it again."*), or its button goes. While the Companion is speaking, and for about a second after, the microphone may hear its own words (a coach reply can say *"switch to Spotter mode"*), so in a sentence heard then (or one it started speaking during) only a weight-off phrase is acted on; with a lifter active, a command in it shows *"Not acted on while the Companion was speaking. Say it again."* as a notice, and you can say it again once it stops. Once you turn Voice off, nothing it was still hearing is acted on, except a weight-off phrase, which is still sent. If the browser stops listening before it has confirmed all of what you said, only a weight-off phrase in it is acted on, and with a lifter active a notice asks you to say it again (after the usual pause, what was heard is acted on as heard), and words said while one lifter was active aren't acted on for another lifter picked before you finished, again except a weight-off phrase. Words dropped this way (its own speech, another lifter's, unconfirmed, or with no lifter active) don't stay on the heard line. If the phone has lost its connection to the Tonal, nothing is sent and the reply says so: for a weight off, it says to use the power switch on the back of the Tonal if the motor is still pulling (not a handle or Tonal button: the weight's state isn't known then, and those toggle it), and there is no "done" sound; a tapped button stays, to tap again once the connection is back. The Companion's own weight button shows *"Not connected: nothing changed."* the same way. (Sent means handed to an open connection: one the browser hasn't yet noticed is gone counts as sent.) A *"next exercise"* or *"previous exercise"* with nothing to move to says nothing changed.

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

On the Tonal's **On-Device Vosk** mic, only the weight-off phrases act directly; a relative weight step (*"Add 5 pounds"*, *"Drop 5 pounds"*) or *"Skip rest"* shows a button you tap to apply, and the other commands, *"Set weight to 45 pounds"* and *"Weight on"* included, only get a coach reply (see §1, step 5).

---

## 4. Troubleshooting

- **On-device Voice stays on `Loading...`:** Ensure the Tonal has Wi-Fi internet access for the one-time ~40 MB Vosk model download from `alphacephei.com`. After it finishes once, it works 100% offline.
- **Phone Companion mic says "Microphone requires HTTPS":** Make sure you opened `https://<TONAL_IP>:53443/companion` (not `http://...:53013/companion`) and completed the CA trust step (especially iOS **Certificate Trust Settings**).
- **HTTPS page shows a certificate warning on iOS:** Confirm you toggled **ON** trust under **Settings → General → About → Certificate Trust Settings** after installing the profile.
- **HTTPS worked, then broke after the Tonal restarted (v2.31.0 or older):** the kiosk replaced the Root CA at boot ([#294](https://github.com/brombomb/swonal-ui/issues/294)). Update the kiosk, remove the old **Swonal Local Root CA** from your phone, then download and trust `http://<TONAL_IP>:53013/api/tls/ca.crt` again. From then on it survives restarts.
- **HTTPS broke after rolling the kiosk back to v2.31.0 or older:** older builds don't read the Root CA this version keeps, so they make a new one on their next HTTPS start. Treat it like a first setup: remove the **Swonal Local Root CA** your phone trusts now, download and trust `http://<TONAL_IP>:53013/api/tls/ca.crt` from the rolled-back kiosk, and check that `https://<TONAL_IP>:53443/companion` loads. Updating again later means one more re-trust.
