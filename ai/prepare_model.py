"""Explicit, build-time download only. The running application stays offline."""
import hashlib
import os
import shutil
import tempfile
import time
import urllib.request
from pathlib import Path

from bge import MODEL_ID, MODEL_REVISION, MODEL_WEIGHTS_SHA256, VOCAB_SHA256


def prepare(directory: Path):
    directory.mkdir(parents=True, exist_ok=True)
    for name, expected in (("vocab.txt", VOCAB_SHA256), ("model.safetensors", MODEL_WEIGHTS_SHA256)):
        path = directory / name
        if path.exists() and digest(path) == expected:
            continue
        url = f"https://huggingface.co/{MODEL_ID}/resolve/{MODEL_REVISION}/{name}?download=true"
        for attempt in range(3):
            try:
                with tempfile.TemporaryDirectory(dir=directory) as work:
                    temp = Path(work) / name
                    with urllib.request.urlopen(url, timeout=90) as response, temp.open("wb") as fp:
                        shutil.copyfileobj(response, fp)
                    if digest(temp) != expected:
                        raise ValueError(f"Invalid digest for {name}")
                    os.replace(temp, path)
                break
            except OSError:
                if attempt == 2:
                    raise
                time.sleep(2 ** (attempt + 1))


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


if __name__ == "__main__":
    prepare(Path(__file__).with_name("model"))
