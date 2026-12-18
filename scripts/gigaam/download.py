"""Pin the benchmarked GigaAM and Silero weights at image build time."""
import hashlib
import pathlib
import time
import urllib.request

GIGA = "https://huggingface.co/Smirnov75/GigaAM-v3-sherpa-onnx/resolve/6888903da215c7735f51101d939f3bfa679fb2b8/gigaam_v3_e2e_rnnt_"
SILERO = "https://raw.githubusercontent.com/snakers4/silero-vad/446da2ad95fc90d67a3b12e12ea3f5410b9b3ec4/"


def fetch(url, name, digest):
    for attempt in range(3):
        try:
            checksum = hashlib.sha256()
            with urllib.request.urlopen(url, timeout=90) as response, pathlib.Path(name).open("wb") as f:
                while chunk := response.read(1024 * 1024):
                    checksum.update(chunk)
                    f.write(chunk)
            if checksum.hexdigest() != digest:
                raise ValueError(f"Checksum mismatch: {name}")
            return
        except OSError:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


for filename, digest in {
    "encoder_int8.onnx": "2cac62d0c270bd128f898f2be1a2d34780d524a6e9483888ebac7b00f97410f1",
    "decoder.onnx": "781971998e6a355d6a714f6932a30eab295e7ba0d14fd7e0f78c83b87e811860",
    "joint.onnx": "602ff7017a93311aad34df1437c8d7f49911353c13d6eae7a6ee7b041339465c",
    "tokens.txt": "7ddf22514c42c531358182c81446a8159771e9921019f09ae743ea622d40221d",
}.items():
    fetch(GIGA + filename + "?download=true", filename, digest)
fetch(SILERO + "src/silero_vad/data/silero_vad.onnx", "silero.onnx", "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31")
