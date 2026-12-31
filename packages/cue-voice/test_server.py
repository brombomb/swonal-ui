import http.client
import json
import os
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

import server


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.made = []
        self.samples = [0.0, 0.25, -0.5]

        def synthesize(text, speaker, speed):
            self.made.append((text, speaker, speed))
            return self.samples, 24000

        self.clips = server.Clips(self.tmp.name, synthesize)
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(self.clips))
        threading.Thread(target=self.http.serve_forever, daemon=True).start()

    def tearDown(self):
        self.clips.close()
        self.http.shutdown()
        self.http.server_close()
        self.tmp.cleanup()

    def post(self, body, path="/v1/audio/speech"):
        con = http.client.HTTPConnection("127.0.0.1", self.http.server_port, timeout=5)
        con.request("POST", path, body if isinstance(body, bytes) else json.dumps(body))
        res = con.getresponse()
        out = res.status, res.read()
        con.close()
        return out

    def test_a_clip_is_made_once_per_voice_and_text(self):
        first = self.post({"input": "Hello", "voice": "male"})
        self.assertEqual(200, first[0])
        self.assertEqual(b"RIFF", first[1][:4])
        self.assertEqual(first, self.post({"input": "Hello", "voice": "male", "response_format": "wav"}))
        self.post({"input": "Hello", "voice": "female"})
        self.post({"input": "Hello", "voice": "male", "speed": 1.28})
        self.assertEqual([("Hello", 16, 1.0), ("Hello", 3, 1.0), ("Hello", 16, 1.28)], self.made)

    def test_bad_requests_are_refused(self):
        for body in (b"nope", b"[]", {"voice": "male"}, {"input": " ", "voice": "male"}, {"input": 5, "voice": "male"},
                     {"input": "x", "voice": "../x"}, {"input": "x", "voice": []},
                     {"input": "x" * 2001, "voice": "male"}, {"input": "x", "voice": "male", "response_format": "mp3"},
                     {"input": "x", "voice": "male", "speed": 9}, {"input": "x", "voice": "male", "speed": "fast"}):
            self.assertEqual(400, self.post(body)[0], body)
        self.assertEqual(413, self.post(b"x" * 20000)[0])
        self.assertEqual(404, self.post({}, "/other")[0])
        self.assertEqual([], self.made)

    def test_one_connection_serves_clip_after_clip(self):
        con = http.client.HTTPConnection("127.0.0.1", self.http.server_port, timeout=5)
        con.connect()
        socket = con.sock
        for text in ("One", "Two"):
            con.request("POST", "/v1/audio/speech", json.dumps({"input": text, "voice": "male"}))
            self.assertEqual(b"RIFF", con.getresponse().read()[:4])
            self.assertIs(socket, con.sock)
        con.close()

    def work(self, clips=None):
        threading.Thread(target=(clips or self.clips).work, daemon=True).start()

    def wait(self, what, condition):
        end = time.monotonic() + 5
        while not condition():
            self.assertLess(time.monotonic(), end, what)
            time.sleep(0.01)

    def prepare(self, *texts, voice="male"):
        status, body = self.post({"clips": [{"input": t, "voice": voice, "speed": 1.28} for t in texts]}, "/v1/clips/prepare")
        return status, json.loads(body).get("ready")

    def texts(self):
        return [text for text, _, _ in self.made]

    def test_a_list_is_made_in_the_background_in_order(self):
        self.assertEqual((200, [False, False]), self.prepare("One", "Two"))
        self.assertEqual(2, self.clips.left())
        self.work()
        self.wait("both made", lambda: self.clips.left() == 0)
        self.assertEqual((200, [True, True]), self.prepare("One", "Two"))
        self.assertEqual(200, self.post({"input": "One", "voice": "male", "speed": 1.28})[0])
        self.assertEqual(["One", "Two"], self.texts())
        self.prepare("Two", "Three")
        self.wait("only the new one", lambda: self.clips.left() == 0)
        self.assertEqual(["One", "Two", "Three"], self.texts())

    def test_a_restart_goes_on_with_the_list(self):
        self.prepare("One", "Two")
        again = server.Clips(self.tmp.name, self.clips.synthesize)
        self.addCleanup(again.close)
        self.work(again)
        self.wait("made after the restart", lambda: again.left() == 0)
        self.assertEqual(["One", "Two"], self.texts())

    def test_a_broken_saved_list_is_no_reason_to_stop(self):
        for junk in ("", "[{", "5", '[{"input": 1}]', '{"a": 1}'):
            self.clips.list_file.write_text(junk)
            self.assertEqual(0, server.Clips(self.tmp.name, self.clips.synthesize).left(), junk)

    def test_a_clip_that_fails_holds_up_no_other(self):
        inner, failing = self.clips.synthesize, [True]

        def synthesize(text, speaker, speed):
            if text == "Bad" and failing[0]:
                raise RuntimeError("no")
            return inner(text, speaker, speed)

        self.clips.synthesize = synthesize
        self.prepare("Bad", "Good")
        self.work()
        self.wait("the other is made", lambda: self.clips.left() == 1 and self.clips.retry_at)
        self.assertEqual((200, [False, True]), self.prepare("Bad", "Good"))
        failing[0] = False
        with self.clips.changed:
            self.clips.retry_at = {p: 0 for p in self.clips.retry_at}
            self.clips.changed.notify_all()
        self.wait("tried again", lambda: self.clips.left() == 0)

    def test_a_request_goes_before_the_list_and_a_finished_clip_waits_for_nothing(self):
        self.clips.get("Done", "male")
        inner, busy, go = self.clips.synthesize, threading.Event(), threading.Event()

        def synthesize(text, speaker, speed):
            busy.set()
            go.wait(5)
            return inner(text, speaker, speed)

        self.clips.synthesize = synthesize
        self.prepare("One", "Two", "Three")
        self.work()
        self.assertTrue(busy.wait(5))
        self.assertEqual(200, self.post({"input": "Done", "voice": "male"})[0])
        self.assertEqual(["Done"], self.texts())
        asked = threading.Thread(target=self.post, args=({"input": "Now", "voice": "male"},))
        asked.start()
        self.wait("the request waits", lambda: self.clips.asked == 1)
        go.set()
        asked.join(5)
        self.wait("all made", lambda: self.clips.left() == 0)
        self.assertEqual(["Done", "One", "Now", "Two", "Three"], self.texts())

    def test_bad_lists_are_refused(self):
        for body in ([], {}, {"clips": "x"}, {"clips": [{"input": "x"}]}, {"clips": [5]},
                     {"clips": [{"input": "x", "voice": "male"}] * 1001}):
            self.assertEqual(400, self.post(body, "/v1/clips/prepare")[0], str(body)[:60])
        self.assertEqual(0, self.clips.left())

    def test_wanted_clips_are_never_trimmed(self):
        self.clips.max_bytes = 110  # each clip is 50 bytes
        self.prepare("a", "b", "c")
        self.work()
        self.wait("all kept", lambda: self.clips.left() == 0)
        self.clips.get("d", "male")
        self.assertEqual((200, [True] * 3), self.prepare("a", "b", "c"))

    def test_silence_is_an_error_and_not_kept(self):
        self.samples = []
        self.assertEqual(500, self.post({"input": "Hello", "voice": "male"})[0])
        self.assertEqual([], list(Path(self.tmp.name).iterdir()))

    def test_the_oldest_clips_go_first(self):
        self.clips.max_bytes = 110  # each clip is 50 bytes
        for i, text in enumerate("abc"):
            self.clips.get(text, "male")
            for path in Path(self.tmp.name).glob("*.wav"):
                if path.stat().st_mtime > 1000:
                    os.utime(path, (i, i))
        self.clips.get("b", "male")
        self.clips.get("c", "male")
        self.assertEqual(3, len(self.made))


if __name__ == "__main__":
    unittest.main()
