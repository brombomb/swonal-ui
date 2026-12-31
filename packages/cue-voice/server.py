"""Renders "Spoken Cues" with the free Kokoro voices, on a home server such as a Raspberry Pi.

Speaks the OpenAI speech call (POST /v1/audio/speech with "input" and "voice", answers WAV), so the kiosk isn't
tied to this service. A finished clip is kept on disk and never rendered twice. POST /v1/clips/prepare takes a whole
list and renders it in the background, also with the kiosk off and after a restart. No sign-in: it only makes speech,
so keep it on the home network.
"""
import hashlib
import json
import os
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

VOICES = {"female": 3, "male": 16}  # Kokoro v1.0 speakers af_heart and am_michael
MAX_TEXT = 2000
MAX_BODY = 16 * 1024
MAX_LIST = 1000
MAX_LIST_BODY = 2 * 1024 * 1024
RETRY_SECONDS = 600  # a clip that couldn't be made waits this long, and the others go on
REVISION = "kokoro-v1_0-2"  # part of every clip's name: change it when clips would sound different


def load_engine(model_dir, threads):
    import sherpa_onnx

    model = sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
            model=f"{model_dir}/model.onnx",
            voices=f"{model_dir}/voices.bin",
            tokens=f"{model_dir}/tokens.txt",
            data_dir=f"{model_dir}/espeak-ng-data",
            lexicon=f"{model_dir}/lexicon-us-en.txt",
        ),
        num_threads=threads,
    )
    engine = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=model, max_num_sentences=1))

    def synthesize(text, speaker, speed):
        audio = engine.generate(text, sid=speaker, speed=speed)
        return audio.samples, audio.sample_rate

    return synthesize


class BadRequest(ValueError):
    pass


def check_clip(body):
    """(text, voice, speed) of a request, or BadRequest saying what is wrong with it."""
    try:
        text, voice = body["input"], body["voice"]
    except (KeyError, TypeError):
        raise BadRequest("needs JSON with input and voice") from None
    if not isinstance(text, str) or not text.strip() or len(text) > MAX_TEXT:
        raise BadRequest(f"input: 1 to {MAX_TEXT} characters")
    if not isinstance(voice, str) or voice not in VOICES:
        raise BadRequest("voice: " + " or ".join(sorted(VOICES)))
    speed = body.get("speed", 1.0)
    if isinstance(speed, bool) or not isinstance(speed, (int, float)) or not 0.5 <= speed <= 2.0:
        raise BadRequest("speed: 0.5 to 2")
    return text.strip(), voice, speed


class Clips:
    def __init__(self, folder, synthesize, max_bytes=500 * 1024 * 1024):
        self.folder = Path(folder)
        self.folder.mkdir(parents=True, exist_ok=True)
        self.synthesize = synthesize
        self.max_bytes = max_bytes
        self.lock = threading.Lock()  # one at a time, so the Pi keeps room for the Swonal server
        self.changed = threading.Condition()  # guards the four below
        self.wanted = {}  # path: (text, voice, speed), in the order to make them
        self.retry_at = {}
        self.asked = 0  # requests waiting for a clip: they go before the list
        self.closed = False
        self.list_file = self.folder / "wanted.json"
        self._load_list()

    def _path(self, text, voice, speed):
        name = hashlib.sha256(f"{REVISION}|{voice}|{speed:.2f}|{text}".encode()).hexdigest() + ".wav"
        return self.folder / name

    def get(self, text, voice, speed=1.0):
        path = self._path(text, voice, speed)
        try:  # a finished clip never waits for the one being made
            os.utime(path)
            return path.read_bytes()
        except FileNotFoundError:
            pass
        with self.changed:
            self.asked += 1
        try:
            with self.lock:
                self._make(path, text, voice, speed)
                return path.read_bytes()
        finally:
            with self.changed:
                self.asked -= 1
                self.changed.notify_all()

    def _make(self, path, text, voice, speed):
        if path.exists():
            os.utime(path)
        else:
            self._render(text, VOICES[voice], speed, path)
            self._trim(keep=path)

    def prepare(self, clips):
        """Makes [clips] in the background, in this order and instead of an earlier list. Says which are ready."""
        wanted = {self._path(*clip): clip for clip in clips}
        with self.changed:
            if list(wanted.items()) != list(self.wanted.items()):
                part = self.list_file.with_suffix(".part")
                with open(part, "w", encoding="utf-8") as out:
                    json.dump([{"input": t, "voice": v, "speed": s} for t, v, s in wanted.values()], out)
                    out.flush()
                    os.fsync(out.fileno())
                part.replace(self.list_file)
                self.wanted = wanted
                self.retry_at = {p: at for p, at in self.retry_at.items() if p in wanted}
                self.changed.notify_all()
        return [self._path(*clip).exists() for clip in clips]

    def _load_list(self):
        try:
            clips = [check_clip(c) for c in json.loads(self.list_file.read_text(encoding="utf-8"))[:MAX_LIST]]
        except FileNotFoundError:
            return
        except (OSError, ValueError, TypeError, KeyError) as err:
            print(f"the saved list can't be read, waiting for a new one: {err}", flush=True)
            return
        self.wanted = {self._path(*clip): clip for clip in clips}

    def left(self):
        with self.changed:
            return sum(not path.exists() for path in self.wanted)

    def close(self):
        with self.changed:
            self.closed = True
            self.changed.notify_all()

    def work(self):
        """Makes the wanted clips, one after another, until [close]."""
        while True:
            with self.changed:
                if self.closed:
                    return
                now = time.monotonic()
                missing = [p for p in self.wanted if not p.exists()]
                path = next((p for p in missing if self.retry_at.get(p, now) <= now), None)
                if self.asked or path is None:
                    # Nothing to do now: a new list, the end of a request or a clip's next try wakes it
                    waits = [self.retry_at[p] - now for p in missing if p in self.retry_at]
                    self.changed.wait(max(0.1, min(waits)) if waits else None)
                    continue
                clip = self.wanted[path]
            try:
                with self.lock:
                    self._make(path, *clip)
                with self.changed:
                    self.retry_at.pop(path, None)
            except Exception as err:  # the others can still work
                print(f"could not make a clip, trying again later: {err}", flush=True)
                with self.changed:
                    self.retry_at[path] = time.monotonic() + RETRY_SECONDS

    def _render(self, text, speaker, speed, path):
        import numpy as np

        samples, rate = self.synthesize(text, speaker, speed)
        samples = np.asarray(samples, dtype=np.float32)
        peak = float(np.abs(samples).max()) if samples.size else 0.0
        if peak == 0.0:
            raise RuntimeError("the voice made no sound")
        part = path.with_suffix(".part")
        with open(part, "wb") as file:
            with wave.open(file, "wb") as out:
                out.setnchannels(1)
                out.setsampwidth(2)
                out.setframerate(rate)
                out.writeframes((samples / peak * 0.9 * 32767).astype("<i2").tobytes())
            file.flush()
            os.fsync(file.fileno())  # a power cut must not leave half a clip under its final name
        part.replace(path)

    def _trim(self, keep):
        with self.changed:
            wanted = set(self.wanted)
        clips = sorted(self.folder.glob("*.wav"), key=lambda p: p.stat().st_mtime)
        total = sum(p.stat().st_size for p in clips)
        for path in clips:
            if total <= self.max_bytes:
                return
            if path != keep and path not in wanted:
                total -= path.stat().st_size
                path.unlink()


def make_handler(clips):
    class Handler(BaseHTTPRequestHandler):
        # Keeps the connection open after an answer: closing it at once can cut off the end of a clip
        protocol_version = "HTTP/1.1"
        timeout = 30
        disable_nagle_algorithm = True

        def do_GET(self):
            if self.path == "/health":
                self._json(200, {"ok": True, "voices": sorted(VOICES), "left": clips.left()})
            else:
                self._json(404, {"error": "not found"})

        def do_POST(self):
            if self.path not in ("/v1/audio/speech", "/v1/clips/prepare"):
                self.close_connection = True  # the body stays unread
                return self._json(404, {"error": "not found"})
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = 0
            most = MAX_BODY if self.path == "/v1/audio/speech" else MAX_LIST_BODY
            if not 0 < length <= most:
                self.close_connection = True
                return self._json(413 if length > most else 400, {"error": "bad length"})
            try:
                body = json.loads(self.rfile.read(length))
            except ValueError:
                return self._json(400, {"error": "needs JSON"})
            if self.path == "/v1/clips/prepare":
                return self._prepare(body)
            try:
                text, voice, speed = check_clip(body)
                if body.get("response_format", "wav") != "wav":
                    raise BadRequest("response_format: wav only")
            except BadRequest as err:
                return self._json(400, {"error": str(err)})
            try:
                clip = clips.get(text, voice, speed)
            except Exception as err:  # keep serving; the kiosk falls back to its own voice
                self.log_error("render failed: %s", err)
                return self._json(500, {"error": "could not make this clip"})
            self._send(200, "audio/wav", clip)

        def _prepare(self, body):
            wanted = body.get("clips") if isinstance(body, dict) else None
            if not isinstance(wanted, list) or len(wanted) > MAX_LIST:
                return self._json(400, {"error": f"clips: a list, {MAX_LIST} at most"})
            try:
                wanted = [check_clip(clip) for clip in wanted]
            except BadRequest as err:
                return self._json(400, {"error": str(err)})
            try:
                ready = clips.prepare(wanted)
            except OSError as err:
                self.log_error("could not keep the list: %s", err)
                return self._json(500, {"error": "could not keep the list"})
            self._json(200, {"ready": ready})

        def _json(self, status, value):
            self._send(status, "application/json", json.dumps(value).encode())

        def _send(self, status, kind, data):
            try:
                self.send_response(status)
                self.send_header("Content-Type", kind)
                self.send_header("Content-Length", str(len(data)))
                if self.close_connection:
                    self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True

    return Handler


def main():
    synthesize = load_engine(os.environ.get("MODEL_DIR", "/model"), int(os.environ.get("THREADS", "2")))
    clips = Clips(os.environ.get("CLIP_DIR", "/clips"), synthesize)
    server = ThreadingHTTPServer(("0.0.0.0", int(os.environ.get("PORT", "8880"))), make_handler(clips))
    server.daemon_threads = True
    threading.Thread(target=clips.work, daemon=True).start()
    print("cue voices ready", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
