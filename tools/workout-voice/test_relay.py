import asyncio
import base64
import hmac
import json
import struct
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

import relay


class VoiceTrial(unittest.IsolatedAsyncioTestCase):
    async def test_two_saved_sets_on_one_paired_mock_call(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "code"
            accepted = asyncio.get_running_loop().create_future()
            original = asyncio.start_server

            async def start(callback, host, port, **kwargs):
                server = await original(callback, host, 0, **kwargs)
                accepted.set_result(server.sockets[0].getsockname()[1])
                return server

            args = Namespace(mock=True, device_forward=False, code_file=file)
            with patch.object(relay.asyncio, "start_server", start):
                task = asyncio.create_task(relay.serve(args, None))
                writer = None
                try:
                    port = await asyncio.wait_for(accepted, 3)
                    reader, writer = await asyncio.open_connection("127.0.0.1", port)
                    nonce = base64.b64encode(bytes(range(24))).decode()
                    def proof(role):
                        return base64.b64encode(hmac.digest(file.read_text().strip().encode(),
                                                           (role + ":" + nonce).encode(), "sha256")).decode()
                    await relay.send(writer, type="challenge", nonce=nonce)
                    self.assertEqual(proof("relay"), (await relay.receive(reader))["proof"])
                    await relay.send(writer, type="paired", proof=proof("trainer"))
                    self.assertTrue((await relay.receive(reader))["mock"])
                    for number in (1, 2):
                        await relay.send(writer, type="completed_set", set=number, exercise="Row", reps=8, weightLb=25)
                        self.assertEqual(number, (await relay.receive(reader))["number"])
                        pcm = base64.b64encode(struct.pack("<480h", *([800] * 480))).decode()
                        for _ in range(3):
                            await relay.send(writer, type="audio", pcm=pcm)
                        self.assertEqual("speaking", (await relay.receive(reader))["type"])
                        samples = 0
                        while True:
                            event = await asyncio.wait_for(relay.receive(reader), 2)
                            if event["type"] == "listening":
                                break
                            samples += len(base64.b64decode(event["pcm"])) // 2
                        self.assertEqual(12000, samples)
                finally:
                    if writer:
                        writer.close()
                        await writer.wait_closed()
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)

    def test_current_screen_separates_rep_goal_and_both_maxes(self):
        data = dict(exercise="Press", targetReps=5, currentReps=0, repsRemaining=5,
                    selectedLoadLb=30, heaviestLoggedLb=40, estimatedOneRepMaxLb=46.7,
                    heartRate=140, privateNote="omit")
        event = relay.workout_state(data)
        record = json.loads(event["item"]["content"][0]["text"].split(": ", 1)[1])
        self.assertEqual({k: v for k, v in data.items() if k not in ("privateNote", "heartRate")}, record)
        self.assertNotIn("currentReps", relay.workout_state({"phase": "weight off"})["item"]["content"][0]["text"])
        with self.assertRaises(ValueError):
            relay.workout_state({"selectedLoadLb": float("nan")})

    def test_context_is_read_only_and_stale_pulse_is_rejected(self):
        event = dict(exercise="Row", set=2, reps=9, weightLb=25, heartRate=dict(bpm=125, ageMs=7999, zone=2))
        content = relay.completed_set(event)["item"]["content"][0]["text"]
        self.assertEqual(125, json.loads(content.split(": ", 1)[1])["heartRateAtSetUpdate"]["bpm"])
        event["heartRate"]["ageMs"] = 8000
        with self.assertRaises(ValueError):
            relay.completed_set(event)


if __name__ == "__main__":
    unittest.main()
