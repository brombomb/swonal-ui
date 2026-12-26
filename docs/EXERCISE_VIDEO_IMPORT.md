# Exercise video packs

Exercise demonstrations can be installed separately from training programs on a Tonal V1 trainer or the optional Swonal server. Each imported clip is associated with a movement in the installed exercise catalog and can play during any workout. Video files are optional, stored locally, and survive ordinary application updates.

## ZIP structure

Create a ZIP containing only files beneath `animations/`, using the same filename convention as a program catalog's animations. For example:

```text
exercise-videos.zip
└── animations/
    ├── barbell-bicep-curl.mp4
    └── bench-press.mp4
```

- Use the exact stable `key` from [the exercise catalog](../packages/catalog/exercises.json) or an already imported movement's `catalogKey`. Match the actual motion, attachment, body position, sides and tracking. Similar exercise names are insufficient.
- Keys contain lowercase ASCII letters and digits separated by single hyphens, up to 128 characters. Filenames must end in `.mp4`. Include only one file per key.
- Include 1–256 files. Each file must be 32 bytes to 4 MiB. The archive and total extracted size must each be at most 128 MiB. Split a larger collection into multiple packs.
- ZIP only the files. Omit directory entries, additional parent folders, databases, manifests, thumbnails, hidden files, encryption and platform metadata. The ZIP path must be exactly `animations/<catalog-key>.mp4`.

For example, from a folder containing `animations/` with only the intended MP4s:

```sh
zip -D -X exercise-videos.zip animations/*.mp4
```

## Video encoding for Tonal V1

| Setting | Recommended value |
| --- | --- |
| Container | MP4, fast start |
| Video codec | H.264 Baseline |
| Pixel format | YUV 4:2:0 (`yuv420p`) |
| Landscape | 480 × 360 |
| Portrait | 360 × 640 |
| Frame rate | 24 fps |
| Audio | None |
| File size | Up to 4 MiB |

For example, encode a landscape source with FFmpeg while preserving aspect ratio:

```sh
ffmpeg -i source.mp4 -an -c:v libx264 -profile:v baseline -pix_fmt yuv420p \
  -vf 'scale=480:360:force_original_aspect_ratio=decrease,pad=480:360:(ow-iw)/2:(oh-ih)/2' \
  -r 24 -movflags +faststart -crf 24 animations/barbell-bicep-curl.mp4
```

Review the resulting clip before distribution. Show the correct setup, one complete controlled repetition and return to the starting position. Include both sides when the movement requires them. Check playback on the target trainer. Include only videos whose exercise technique and right to distribute have been reviewed. The importer verifies ZIP integrity, size and the MP4 file marker. It does not verify the codec or certify exercise technique.

## Install and update

1. Open the trainer's companion or the server web interface, sign in if required, and open **Settings → Exercises → Import exercise videos**.
2. Select the ZIP. To replace custom videos or images already assigned to matching exercises, enable **Overwrite existing media**. Select **Import videos** and keep the page open until the result appears.
3. Review the available and skipped exercise keys. A pack may omit exercises. Unmatched, ambiguous or deleted exercise keys are skipped, as are exercises with custom media when overwrite is disabled.
4. Open a workout using an imported exercise and check the form demo card. The profile's existing form demo visibility setting still applies.

Blank media slots and exact stock category diagrams are eligible for replacement. Re-importing a pack can replace previously imported demonstrations, including a program-provided `program-<key>.mp4` clip. By default, custom URLs and custom images are preserved. Enabling overwrite replaces the active media assignment for any matching exercise, including custom URLs and images. Media for exercises omitted from the ZIP is unaffected. Existing exercise definitions, workouts and programs are not created by a video import. If a movement is missing, import its program or create its catalog entry first.

The importer gives each video a content-addressed filename under `/media/`. Re-importing the same bytes is idempotent. Updated videos receive a new file so an in-progress playback or cached URL can finish using the old content. The database stores the selected device-local media URL. Old files are retained so previously selected or cached URLs continue to resolve. A partial or invalid archive is rejected before any exercise is changed. If authentication expires before commit, newly published files from that failed import are removed. A committed import remains available and refreshes the exercise list even if the request disconnects.

Imported video assignments are local to the trainer or server where the pack is installed. Import the same ZIP on every device that needs the videos. Overwrite consent applies only to that installation. Exercise sync continues to carry the existing shared media URL and does not transmit the pack assignment or video bytes, so custom media on another device stays intact even with older sync peers. A manual media edit on the local exercise clears its imported selection when the URL changes. Saving the current imported URL again keeps the existing shared URL and local assignment. Device database backups preserve the local assignment; retain the media directory or re-import the ZIP when restoring to another installation. Program imports that contain animations can still be used independently.

## API

Authenticated clients may send a raw ZIP as `POST /api/exercises/videos/import` with `Content-Type: application/octet-stream`, a fixed `Content-Length`, and the usual authentication credentials. To explicitly replace custom media, append `?overwrite=true`. Omitting this query parameter preserves custom media. A successful response contains the number of matching clips made available and the skipped keys:

```json
{"imported": 2, "skipped": ["unknown-exercise"]}
```

A repeated import reports the same available count. It does not create duplicate exercise entries or rewrite unchanged URLs.
