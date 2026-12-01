# Room styles from the Tonal

Room styles are optional native Home Assistant scene/script shortcuts beside the
music dock. They work with any lighting system or visualizer controlled by Home
Assistant. No Spotify, Hue, microphone, audio-capture or motor integration is added.

In **Application Settings → Network & TLS → Home Assistant Integration**, configure
the existing HA URL and access token, then choose **Configure room styles**. Enter
one `Label = entity_id` per line, for example:

```text
Smooth = script.room_smooth
Prism = script.room_prism
Vortex = script.room_vortex
Silk = script.room_silk
Chaos = script.room_chaos
```

These are examples: create your own HA scripts/scenes and enter their actual entity
IDs. At most eight styles are supported. Clear the list to hide the music-dock
button. Optionally set a separate restore action such as `script.room_restore`.
Credentials continue to use the existing encrypted HA configuration; the style
list contains only labels and entity IDs and stays local to the tablet.

Select a style to start or switch its room automation. Each tap makes one HA
`scene.turn_on` or `script.turn_on` request. The buttons disable while that request
is pending. The last successfully requested style is remembered. A successful
response means HA accepted the action; Swonal does not claim that a downstream
light show or TV has started. Network/authentication errors leave the previous
selection intact and allow a retry. There is no automatic request on startup,
reopening the dialog or saving configuration.

For a room with smart ambient lights and overhead switches, the HA script can turn
on the ambient lights, turn off the overheads and select a visualizer preset. Keep
music playback out of those scripts to preserve the current Spotify Connect device.
The visualizer must expose its own authenticated HA integration; configuring a
scene shortcut does not provide one automatically.

**Stop & restore lights** runs only the configured restore action. HA owns the
snapshot and restore logic: capture the original room state once on the transition
from stopped to running, retain it while switching styles, then restore it when
stopping. Swonal does not infer the previous light state or restore lights when an
unrelated workout ends.
