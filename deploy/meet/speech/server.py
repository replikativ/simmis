"""Turns the speech of calls and files into text with Parakeet, on the processors of this computer.

The transcriber of Jitsi (Jigasi) sends the sound of each person apart, in pieces of 1.5 seconds,
over the WebSocket protocol of Skynet:

  a piece     60 bytes "<person>|<language>" filled up with zeros, then 16 bit samples, 16 kHz, one channel
  the end     one zero byte
  an answer   {"type": "interim" or "final", "participant_id": ..., "text": ..., "variance": 1.0}

A file comes to the path /file, or to /now if somebody waits for it: its bytes in as many pieces as you like, then the
text "end". The answers are {"start": seconds, "text": ...} for each sentence and then {"done": true}, or
{"error": "sound"} if there is no sound in it that can be read. Calls go first.

Nothing of what people say is written to a file or a log.
"""
import asyncio, hashlib, http, io, itertools, json, logging, os, time, urllib.request

import av
import numpy as np
import transcribe_cpp
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

RATE = 16000
FRAME = 512          # what the detector of speech looks at, 32 ms
SPEAKS, SILENT = 0.5, 0.35   # its probability that somebody begins to speak, and that nobody does any more
BEFORE = int(0.5 * RATE)     # sound from before the detector is sure, so that the first word is whole
AFTER = 0.2          # seconds that stay after the last word
PAUSE = 0.6          # seconds of silence that end a sentence
LONG, SHORT_PAUSE = 10, 0.2  # after so many seconds a shorter pause does too
LONGEST = 24         # seconds. The model takes 30 at once
LEAST = 0.2          # seconds of speech. Less is a click or a breath
GONE = 3             # seconds without any sound from a person who was speaking
LARGEST = 64 << 20   # bytes of a file

HUB = "https://huggingface.co/handy-computer/"
MODELS = {
    "speech": ("parakeet-ultra-Q8_0.gguf", HUB + "parakeet-ultra-gguf/resolve/main/parakeet-ultra-Q8_0.gguf", "007a59761e9258779f189df396b50d12b83bb5b79e66df4b955c230d2f2a0a59"),
    "detector": ("silero-vad-v6.2-F32.gguf", HUB + "silero-vad-v6.2-gguf/resolve/main/silero-vad-v6.2-F32.gguf", "0d871a800c420fdd5d1b17a3aea4296d1c39608f0ff4a9295eb76457eb1c88e6"),
}
log = logging.getLogger("speech")


def model_file(which):
    """The path of a model, which is loaded from the internet at the first start only."""
    name, url, digest = MODELS[which]
    path = os.path.join(os.environ.get("MODELS", "models"), name)
    if not os.path.exists(path):
        log.info("Loading %s", name)
        seen = hashlib.sha256()
        with urllib.request.urlopen(url, timeout=60) as source, open(path + ".part", "wb") as target:
            while block := source.read(1 << 20):
                seen.update(block)
                target.write(block)
        if seen.hexdigest() != digest:
            os.remove(path + ".part")
            raise SystemExit(f"{name} is not the file that was tested")
        os.replace(path + ".part", path)
    return path


class Sentences:
    """Cuts the sound of one person at pauses. `detect` answers the probability of speech for each frame."""

    def __init__(self, detect):
        self.detect = detect
        self.sound = np.zeros(0, np.float32)  # what was not given away yet
        self.judged = 0                       # samples of it that the detector has seen
        self.dropped = 0                      # samples from before it
        self.speech = 0                       # frames with speech in this sentence
        self.start = self.last = None         # samples where speech began, and where it was heard last
        self.pauses = []                      # (length, middle) of the pauses in it

    def cut(self, end, keep):
        """The second in which the sentence up to `end` begins, and its sound. The sound from `keep` on stays."""
        piece = ((self.dropped + self.start) / RATE, self.sound[max(0, self.start - BEFORE):end]) if self.speech * FRAME >= LEAST * RATE else None
        self.sound = self.sound[keep:]
        self.dropped += keep
        self.judged -= keep
        self.start = self.last = None
        self.speech, self.pauses = 0, []
        return piece

    def feed(self, samples):
        """Yields "begins" when somebody begins to speak, and the second and sound of each sentence that has ended,
        or None when it was not speech after all."""
        self.sound = np.concatenate([self.sound, samples])
        whole = (len(self.sound) - self.judged) // FRAME * FRAME
        for p in self.detect(self.sound[self.judged:self.judged + whole]):
            at, self.judged = self.judged, self.judged + FRAME
            if self.start is None:
                if p >= SPEAKS:
                    self.start, self.last, self.speech = at, self.judged, 1
                    yield "begins"
                continue
            if p >= SILENT:
                if at - self.last >= FRAME * 3:
                    self.pauses.append((at - self.last, (at + self.last) // 2))
                self.last, self.speech = self.judged, self.speech + 1
            silence, length = (self.judged - self.last) / RATE, (self.judged - self.start) / RATE
            if silence >= (SHORT_PAUSE if length >= LONG else PAUSE):
                yield self.cut(self.last + int(AFTER * RATE), self.last + int(min(silence, AFTER) * RATE))
            elif length >= LONGEST:
                # Nobody pauses for that long. Take the longest gap between words there was, late in it if possible
                late = [p for p in self.pauses if p[1] - self.start > LONGEST * RATE / 3]
                middle = max(late)[1] if late else self.judged
                frames, judged = self.speech, self.judged
                yield self.cut(middle, middle)
                # What follows goes on without a pause
                self.start, self.last = 0, judged - middle
                self.speech = max(1, min(frames, (judged - middle) // FRAME))
                yield "begins"
        if self.start is None and self.judged > BEFORE:
            drop = self.judged - BEFORE
            self.sound, self.judged = self.sound[drop:], BEFORE
            self.dropped += drop

    def end(self):
        """The sentence that somebody was in the middle of, if any."""
        if self.start is None:
            return
        yield self.cut(len(self.sound), len(self.sound))


class Writer:
    """One model that writes down one sentence after the other, using all processors that it may."""

    def __init__(self):
        self.threads = int(os.environ.get("SPEECH_CPUS", "4"))
        self.model = transcribe_cpp.Model(model_file("speech"), backend="cpu")
        self.session = self.model.session(n_threads=self.threads)
        self.silence = np.zeros(RATE // 2, np.float32)
        self.write(self.silence)
        self.queue, self.count = asyncio.PriorityQueue(), itertools.count()
        self.warned = 0

    def write(self, sound):
        # With silence around it the model writes 50 and not fifty: 76 of 82 numbers in recordings, and 63 without
        sound = np.concatenate([self.silence, sound, self.silence])
        # The model knows itself which of its languages it hears. Jitsi only knows that of the buttons.
        return self.session.run(sound, timestamps="none").text.strip()

    def put(self, sound, answer, later=False):
        """`answer` gets the text of this sound. What came first is first, but files wait for people who speak."""
        self.queue.put_nowait((later, next(self.count), time.monotonic(), sound, answer))

    async def written(self, later=False):
        """Until everything that was put before is written down."""
        done = asyncio.get_running_loop().create_future()

        async def last(_):
            done.done() or done.set_result(None)
        self.put(None, last, later)
        await done

    async def run(self):
        while True:
            later, _, came, sound, answer = await self.queue.get()
            late = time.monotonic() - came
            if not later and late > 10 and time.monotonic() - self.warned > 60:
                self.warned = time.monotonic()
                log.warning("%.0f seconds behind, more people speak than this computer can follow", late)
            try:
                text = await asyncio.to_thread(self.write, sound) if sound is not None else ""
            except Exception as e:
                log.error("A sentence could not be written down: %s", type(e).__name__)
                text = ""
            await answer(text)


class Person:
    def __init__(self, name, reply, writer):
        # A detector of its own for each, because it remembers what it heard. It is small.
        self.detector = transcribe_cpp.Model(model_file("detector"), backend="cpu")
        self.vad = self.detector.vad_session(n_threads=1)
        self.sentences = Sentences(lambda x: self.vad.stream_feed(x).probs if len(x) else [])
        self.name, self.reply, self.writer = name, reply, writer
        self.heard = time.monotonic()
        self.lock = asyncio.Lock()

    def give(self, found):
        for one in found:
            if isinstance(one, str):
                # Without words, but Jitsi takes the time of the first answer for when somebody began to speak
                self.writer.put(None, lambda _: self.reply(self.name, "interim", ""))
            else:
                self.writer.put(one and one[1], lambda text: self.reply(self.name, "final", text))

    async def hear(self, samples):
        self.heard = time.monotonic()
        async with self.lock:
            self.give(await asyncio.to_thread(lambda: list(self.sentences.feed(samples))))

    async def stop(self):
        async with self.lock:
            self.give(list(self.sentences.end()))


async def call(socket, writer):
    """One call. Its people come and go."""
    people = {}

    async def reply(person, kind, text):
        try:
            await socket.send(json.dumps({"id": "", "participant_id": person, "ts": int(time.time() * 1000), "text": text,
                                          "audio": "", "type": kind, "variance": 1.0}))
        except ConnectionClosed:
            pass

    async def watch():
        while True:
            await asyncio.sleep(1)
            for name, person in list(people.items()):
                quiet = time.monotonic() - person.heard
                if quiet > GONE:
                    await person.stop()
                if quiet > 600:
                    del people[name]

    watching = asyncio.create_task(watch())
    try:
        async for message in socket:
            if isinstance(message, str) or message == b"\0":
                break
            name = message[:60].rstrip(b"\0").decode("utf-8", "replace").rpartition("|")[0]
            sound = message[60:]
            if not name or len(sound) % 2 or (name not in people and len(people) >= 100):
                await socket.close(1003)
                break
            if name not in people:
                people[name] = Person(name, reply, writer)
            await people[name].hear(np.frombuffer(sound, "<i2").astype(np.float32) / 32768)
        for person in people.values():
            await person.stop()
        # The transcriber hangs up at once. Who waits gets the last sentences.
        await writer.written()
    except ConnectionClosed:
        pass
    finally:
        watching.cancel()


def sound_of(data):
    """The sound of a file in pieces of ten seconds, whatever it is packed in."""
    with av.open(io.BytesIO(data)) as file:
        resampler, pieces, length = av.AudioResampler(format="s16", layout="mono", rate=RATE), [], 0
        frames = itertools.chain(file.decode(audio=0), [None])
        for frame in frames:
            for part in resampler.resample(frame):
                pieces.append(part.to_ndarray()[0].astype(np.float32) / 32768)
                length += len(pieces[-1])
            if pieces and (frame is None or length >= 10 * RATE):
                yield np.concatenate(pieces)
                pieces, length = [], 0


async def file(socket, writer, later):
    """One file. No more of it is read than was written down, so many files cost no more memory than their bytes."""
    data = bytearray()
    async for message in socket:
        if message == "end":
            break
        data += message if isinstance(message, bytes) else b""
        if len(data) > LARGEST:
            return await socket.send(json.dumps({"error": "limit"}))
    else:
        return

    def answer(start):
        async def send(text):
            try:
                await socket.send(json.dumps({"start": round(start, 1), "text": text}))
            except ConnectionClosed:
                pass
        return send
    detector = await asyncio.to_thread(lambda: transcribe_cpp.Model(model_file("detector"), backend="cpu"))
    vad = detector.vad_session(n_threads=1)
    sentences, pieces = Sentences(lambda x: vad.stream_feed(x).probs if len(x) else []), sound_of(bytes(data))
    try:
        while (piece := await asyncio.to_thread(next, pieces, None)) is not None:
            for one in await asyncio.to_thread(lambda: list(sentences.feed(piece))):
                if isinstance(one, tuple):
                    writer.put(one[1], answer(one[0]), later)
            await writer.written(later)
            await socket.send(json.dumps({"start": round((sentences.dropped + sentences.judged) / RATE, 1), "text": ""}))
        for one in sentences.end():
            if one:
                writer.put(one[1], answer(one[0]), later)
        await writer.written(later)
        await socket.send(json.dumps({"done": True}))
    except (av.error.FFmpegError, IndexError, ValueError) as e:
        log.warning("A file has no sound that can be read: %s", type(e).__name__)
        await socket.send(json.dumps({"error": "sound"}))
    except ConnectionClosed:
        pass


async def main():
    logging.basicConfig(format="%(message)s", level=logging.INFO)
    logging.getLogger("websockets").setLevel(logging.WARNING)
    transcribe_cpp.set_log_callback(lambda level, text: level == 3 and log.error("%s", text.strip()))
    writer = Writer()
    model_file("detector")
    working = asyncio.create_task(writer.run())

    def health(connection, request):
        if request.path == "/health":
            return connection.respond(http.HTTPStatus.OK, "ready\n")

    def came(socket):
        path = socket.request.path
        return file(socket, writer, path == "/file") if path in ("/file", "/now") else call(socket, writer)

    async with serve(came, "0.0.0.0", 8000, process_request=health, max_size=1 << 20):
        log.info("Ready, with %d threads", writer.threads)
        await working


if __name__ == "__main__":
    asyncio.run(main())
