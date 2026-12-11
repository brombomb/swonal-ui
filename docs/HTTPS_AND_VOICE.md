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
- The private keys never leave the Tonal's app-private storage (`filesDir/tls/swonal-local-https.p12`).
- Your existing HTTP Companion stays running on **`http://<TONAL_IP>:53013/companion`**, while the encrypted HTTPS Companion runs side-by-side on **`https://<TONAL_IP>:53443/companion`** (with `wss://` WebSockets).
- The public Root CA certificate is served over HTTP at **`http://<TONAL_IP>:53013/api/tls/ca.crt`** for download. The trainer displays the SHA-256 of the exact file it serves.

### Step-by-Step Setup

#### Step 1: Enable On-Device HTTPS on the Tonal
1. On the Tonal Kiosk, tap **Settings (⚙️) → Application Settings → Network / System**.
2. Tap **Enable On-Device HTTPS (:53443)**.
3. Note the two URLs displayed in the status card:
   - **Root CA Cert:** `http://<TONAL_IP>:53013/api/tls/ca.crt`
   - **Companion TLS:** `https://<TONAL_IP>:53443/companion`
   - **Root CA file SHA-256:** the two lines of hex digits shown on the trainer. The trainer’s **Phone** QR dialog also displays them.

#### Step 2: Verify the Root CA before installing it

Download `swonal-local-ca.crt` from the Root CA Cert URL and save it as a file. If the phone offers to install it immediately, cancel and save the file first. A trusted local file-hashing tool can calculate its SHA-256. For example, save the file to a trusted computer and run the command there.

- macOS: `shasum -a 256 swonal-local-ca.crt`
- Linux: `sha256sum swonal-local-ca.crt`
- Windows PowerShell: `Get-FileHash .\swonal-local-ca.crt -Algorithm SHA256`

Compare all 64 hex digits with **Root CA file SHA-256 on the physical trainer**. Ignore line breaks and letter case. Use the trainer display as the reference and a local hashing tool for the calculation. The download page and any checksum it supplies come over the same unverified connection. If the digests differ, discard the file.

Install the exact file you verified. If you checked it on a computer, transfer that same file over USB or another trusted device-to-device transfer. Downloading it again requires checking the new file.

- **iPhone / iPad:** Open the verified file and install the **Swonal Local Root CA** profile under **Settings → General → VPN & Device Management**. Then enable full trust under **Settings → General → About → Certificate Trust Settings**.
- **Android:** Choose **Settings → Security & privacy → More security settings → Encryption & credentials → Install a certificate → CA certificate** and select the verified file. Menu names vary by manufacturer.

#### Step 3: Open Companion over HTTPS & Use Voice
1. On your phone, open **`https://<TONAL_IP>:53443/companion`**.
   - You should see a padlock icon with no certificate warning.
2. Tap the **Microphone** button in the Companion header and allow microphone access.
3. Speak commands through your phone or AirPods — the phone browser transcribes speech via the Web Speech API and sends the command over encrypted HTTPS/WSS to the Tonal's AI Coach engine, which executes weight, mode, and exercise changes in real time.

> [!NOTE]
> When the trainer’s LAN addresses change, Swonal refreshes the HTTPS listener and keeps the same root CA. A trainer upgrading from an older Swonal keystore may need to verify and install a new root once when that keystore first needs a replacement server certificate. Rescan the trainer’s QR code to use the new address.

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
