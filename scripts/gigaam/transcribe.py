"""Convert the job's 16 kHz mono PCM WAV into timed Russian captions."""
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx as sherpa

MODELS = Path(__file__).resolve().parent
RATE = 16000
PAD = 1920  # 120 ms
MAX_CHARS = 42


def speech_ranges(audio):
    config = sherpa.VadModelConfig()
    vad = config.silero_vad
    vad.model = str(MODELS / "silero.onnx")
    vad.threshold = 0.65
    vad.min_silence_duration = 0.18
    vad.min_speech_duration = 0.45
    vad.max_speech_duration = 20
    detector = sherpa.VoiceActivityDetector(config, buffer_size_in_seconds=120)
    for i in range(0, len(audio), 512):
        detector.accept_waveform(audio[i:i + 512])
    detector.flush()
    ranges = []
    while not detector.empty():
        segment = detector.front
        start = max(0, segment.start - PAD)
        end = min(len(audio), segment.start + len(segment.samples) + PAD)
        if ranges and start < ranges[-1][1]:
            start = ranges[-1][1] = (start + ranges[-1][1]) // 2
        ranges.append([start, end])
        detector.pop()

    for start, end in ranges:
        # Continuous speech can outlast the VAD limit. Cut near a quiet point.
        while end - start > 20 * RATE:
            candidates = range(start + 10 * RATE, start + 18 * RATE, 160)
            cut = min(candidates, key=lambda i: np.mean(audio[i - 720:i + 720] ** 2))
            yield start, cut
            start = cut
        yield start, end


def recognize(audio, ranges):
    recognizer = sherpa.OfflineRecognizer.from_transducer(
        model_type="",  # Detect the NeMo transducer from encoder metadata.
        encoder=str(MODELS / "encoder_int8.onnx"),
        decoder=str(MODELS / "decoder.onnx"),
        joiner=str(MODELS / "joint.onnx"),
        tokens=str(MODELS / "tokens.txt"),
        num_threads=2,
    )
    for start, end in ranges:
        stream = recognizer.create_stream()
        stream.accept_waveform(RATE, audio[start:end])
        recognizer.decode_stream(stream)
        yield start / RATE, end / RATE, stream.result


def timestamp(seconds):
    minutes, ms = divmod(round(seconds * 1000), 60000)
    seconds, ms = divmod(ms, 1000)
    return f"00:{minutes:02}:{seconds:02},{ms:03}"


def cues(start, end, result):
    # SentencePiece marks word boundaries with a space or U+2581.
    words = []
    for token, offset in zip(result.tokens, result.timestamps, strict=True):
        piece = token.replace("▁", " ")
        if not words or piece.startswith(" "):
            words.append([start + offset, ""])
        words[-1][1] += piece.strip()
    words = [(t, word) for t, word in words if word and t < end]
    line = ""
    since = start
    for t, word in words:
        if line and t > since and (len(line) + len(word) >= MAX_CHARS or t - since >= 4 or
                                  (line.endswith((".", "!", "?")) and t - since >= 1)):
            yield since, t, line
            line = ""
            since = t
        line = f"{line} {word}".strip()
    if line:
        yield since, end, line


def main():
    with wave.open("speech.wav") as wav:
        if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (RATE, 1, 2):
            raise ValueError("Expected mono 16 kHz signed 16-bit PCM")
        audio = np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2").astype(np.float32) / 32768
    ranges = list(speech_ranges(audio))
    with open("gigaam.srt", "w", encoding="utf-8") as output:
        if not ranges:
            return
        index = 0
        for start, end, result in recognize(audio, ranges):
            for left, right, line in cues(start, end, result):
                index += 1
                print(index, f"{timestamp(left)} --> {timestamp(right)}", line, "", sep="\n", file=output)


if __name__ == "__main__":
    main()
