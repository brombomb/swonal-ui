# Live camera and rep analysis

This is part 1 of Swonal’s rep analysis.

![Live rep analysis in Phone Companion](screenshots/companion_live_rep_analysis.png)

![Floating live camera on the trainer](screenshots/trainer_live_rep_analysis.png)

The screenshots use a cropped [workout photo by Nenad Stojković](https://commons.wikimedia.org/wiki/File:Strong_woman_performs_shoulder_press_exercise_in_fitness_gym_during_afternoon_workout_session.jpg) under [CC BY 2.0](https://creativecommons.org/licenses/by/2.0) and simulated trainer data.

1. Connect your iPhone or Android phone to the trainer’s local network. Enable **On-Device HTTPS** in the Tonal’s network settings using the [on-device HTTPS guide](HTTPS_AND_VOICE.md). Then open the Tonal’s Companion QR dialog and choose **HTTPS**. Compare the CA file’s SHA-256 with the trainer display and install the verified certificate as described in the guide.
2. Open **Companion → Remote**. Prop up your phone in portrait orientation so its front camera can see the joints you want to follow. For example, a side view helps frame the hips and knees during a squat.
3. With the weight off, tap **Turn on camera**. Remote brings the portrait feed forward and makes the weight control more compact. The preview overlays the parts of the body that the phone can see. The camera keeps running as your workout moves to the next exercise.
4. Start the set as usual. On rep-counted Tonal exercises, the card shows Tonal’s rep count and the time between the last two completed reps under **Per Rep**. The metrics bar sits below the video on the phone and trainer. When consecutive reps have a clear view of the same moving joint, the card shows whether it moved a similar amount, more, or less. This is a comparison with your previous rep. It gives no target range for the exercise.

For squats, deadlifts, and other leg exercises, use a side view that shows your shoulder through your feet. Tracking looks for the hip, knee, and ankle on the same leg and uses that side for movement comparisons. If the phone needs to sit closer, open **Camera options**. You can switch to the rear camera, select an exposed ultra-wide lens, or tap **Zoom out** when the browser offers it.

**Live camera** is also available for timed or off-trainer exercises. It shows the movement overlay. Rep timing and comparisons use rep events from the trainer.

Open **Camera options** and select **Stop camera**. Camera access also ends when you change profiles, leave Remote, or put the browser in the background. Video stays on the phone by default. Swonal requests camera access only.

To watch on the wall screen, enable **Passcode Lock** in the trainer’s **Network & TLS** settings. Open Companion from the **trainer’s HTTPS QR code** and sign in with the passcode. Changing the passcode or turning Passcode Lock off invalidates existing Companion browser sessions. Keep the Swonal workout screen open on the trainer while sharing. Turn on the camera, then choose **Show on trainer** in **Camera options**. The Tonal shows the annotated preview and rep feedback in a floating panel. Drag its **Live camera** header to move it. The panel stays clear of the weight dial. **Stop showing on trainer** closes the panel and keeps the phone preview running. When sharing stops or the connection drops, the trainer clears the preview within a short timeout.

Trainer display sends small annotated images and the live rep summary directly to the trainer over HTTPS. There is no audio capture or recording, and the trainer holds only the latest image in memory. If you normally open Companion through a separate server, use the trainer’s own HTTPS address for this display.

Use a trusted HTTPS origin. The phone browser needs WebAssembly and WebGL. Camera placement, lighting, and phone performance affect tracking. The app serves its model locally and can run from the trainer without an internet connection. A local server serving Companion over trusted HTTPS can also host the feature when connected to the trainer.

Google’s [Pose Landmarker Lite, float16 version 1](https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task) model is bundled locally. SHA-256 `59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a`. The [model card](https://huggingface.co/litert-community/MediaPipe-PoseLandmarker-Lite) lists the Apache 2.0 license. The [license text](../packages/server-app/src/client/public/licenses/mediapipe.txt) ships with the app.
