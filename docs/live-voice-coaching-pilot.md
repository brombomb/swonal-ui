# Live voice coaching pilot

Open **Live Coach** in a solo workout between sets. The native client plays streaming PCM, pauses audio while resistance is engaged, and sends the last saved exercise, set number, reps, and load to the same relay session. It ends the call on leaving the kiosk, profile change, and session completion. This branch includes an API 23 native client and a local relay. See [relay setup](../tools/workout-voice/README.md).

The pilot enables a two-way conversation while a workout is in progress. The lifter starts one call, reports effort out loud during rest, hears the response as audio arrives, and can interrupt or ask a follow-up. Context follows the workout as sets change.

## Implementation sequence

1. Use the existing Studio WebRTC prototype in a current browser to establish a baseline for microphone capture, streamed playback, interruption, and reconnect. The embedded Android WebView on the tested Tonal V1 is too old for the current browser implementation.
2. Prototype native Android API 23 audio with AudioRecord and streaming AudioTrack, using an authenticated WebSocket relay. Keep provider credentials on the relay. Start with one opt-in session, a visible mic indicator, mute and end controls, and one active profile.
3. Keep the session open across sets. In the first pilot, mute capture and pause coaching audio when resistance is active. Resume in rest with the completed set, exercise, load, reps, and any comparable history. Provide only the information needed for the current turn. Heart rate can be included when the lifter opts in and the sample is fresh.
4. On interruption, stop playback, discard queued audio, and reconcile conversation state with the portion that was heard. Keep the standard workout controls available during a call and on network loss. The voice session provides coaching advice and has read-only access to workout context.

## Acceptance on Tonal V1

- [ ] Finish two consecutive sets on one call with zero screen taps after starting it.
- [ ] Report effort verbally and verify the response uses the completed set and correct profile.
- [ ] Interrupt mid-reply and verify the speaker stops and the follow-up uses the conversation so far.
- [ ] Record end-of-speech to first audible reply and interruption to speaker silence. Repeat with music and cable noise.
- [ ] Verify mute, profile change, workout completion, and disconnect release the appropriate audio resources. Verify a disconnected session leaves workout logging and resistance controls usable.

The browser prototype and personalized coaching integration live in Studio. This draft tracks the native Tonal V1 pilot and its acceptance checks. [Realtime conversation and interruption handling](https://developers.openai.com/api/docs/guides/realtime-conversations)
