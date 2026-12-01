# Workout voice relay

Use Python 3.11+ and install `websockets==15.0.1` in a virtual environment. On the host with your authorized Android Debug Bridge connection, forward the host loopback port to the trainer and start a mock session.

```sh
adb -s "$TRAINER_SERIAL" forward --no-rebind tcp:18374 tcp:18373
python relay.py --device-forward --mock
```

Read the eight-digit code from `~/.local/share/swonal-voice-test/test-code` on the relay host. Open **Live Coach** between sets and enter the code. The local mock acknowledges each completed set and plays a half-second tone after speech. Run `python test_relay.py` for the two-set loopback test.

To use a provider, set `OPENAI_API_KEY` in the relay environment and omit `--mock`. The trainer sends microphone audio, current set readings, movement records and saved-set context to the paired relay, which forwards them to the provider. Use **End call** on the trainer, stop the relay, and remove the host forward with `adb -s "$TRAINER_SERIAL" forward --remove tcp:18374`.
