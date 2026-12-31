# Cue voices

Optional. Makes the kiosk's **Spoken Cues** sound more natural, with the free [Kokoro](https://huggingface.co/hexgrad/Kokoro-82M) voices (Apache 2.0).

1. On the machine that runs the Swonal server: `docker compose up -d --build` in this folder.
2. On the kiosk: Settings → Application Settings → Profiles → **Cue Voice**: Female or Male.

Whenever routines change, the kiosk hands over the cues of every profile with a voice picked, whoever is logged in. This service keeps that list and records it by itself, also with the kiosk off and after a restart. The kiosk collects the finished clips and keeps them. A workout never waits for this service: a cue whose clip isn't there yet is read by the kiosk's own voice.

`GET /health` says how many clips are `left` to record.

The kiosk looks for it at its server's address, port 8880. It sends the voice, the text and `speed` (0.5 to 2, 1 when left out). Update this service before the kiosk: an older one ignores `speed`, and the kiosk keeps those slower clips. One without the list (`POST /v1/clips/prepare`), or another speech server, is asked clip by clip while the kiosk is on.

There is no sign-in, so don't open that port to the internet.

Test: `python -m unittest` (needs numpy).
