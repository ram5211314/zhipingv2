"""Offline NumPy inference for the pinned BAAI/bge-small-zh-v1.5 snapshot."""

import hashlib
import json
import math
import os
import re
import struct
import sys
import unicodedata
from itertools import islice
from pathlib import Path
from threading import Lock
from typing import Iterator

# Configure BLAS before NumPy initializes. If another module imported NumPy first,
# use NumPy's single-threaded contraction kernel for all matrix products.
_NUMPY_ALREADY_LOADED = "numpy" in sys.modules
for _variable in (
    "OPENBLAS_NUM_THREADS",
    "OMP_NUM_THREADS",
    "MKL_NUM_THREADS",
    "BLIS_NUM_THREADS",
    "VECLIB_MAXIMUM_THREADS",
):
    os.environ[_variable] = "1"

import numpy as np

MODEL_ID = "BAAI/bge-small-zh-v1.5"
MODEL_REVISION = "7999e1d3359715c523056ef9478215996d62a620"
MODEL_WEIGHTS_SHA256 = "354763b9b1357bc9c44f62c6be2276321081ed2567773608c0d0785b61d5a026"
VOCAB_SHA256 = "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c"
MAX_TOKENS = 192
EMBEDDING_SIZE = 512

_LAYER_COUNT = 4
_HEAD_COUNT = 8
_HEAD_SIZE = 64
_QUERY_PREFIX = "为这个句子生成表示以用于检索相关文章："
_SPECIAL_TOKENS = ("[PAD]", "[UNK]", "[CLS]", "[SEP]", "[MASK]")
_SPECIAL_TOKEN_PATTERN = re.compile("(" + "|".join(map(re.escape, _SPECIAL_TOKENS)) + ")")
_INFERENCE_LOCK = Lock()
_ERF = np.vectorize(math.erf, otypes=[np.float32])


def _read_verified(path: Path, size: int, sha256: str) -> bytes:
    with path.open("rb") as file:
        data = file.read(size + 1)
    if len(data) != size or hashlib.sha256(data).hexdigest() != sha256:
        raise ValueError(f"{path.name} does not match {MODEL_ID} revision {MODEL_REVISION}")
    return data


def _load_weights(directory: Path) -> dict[str, np.ndarray]:
    data = _read_verified(directory / "model.safetensors", 95_827_648, MODEL_WEIGHTS_SHA256)
    start = 8
    header_size, = struct.unpack_from("<Q", data)
    payload = start + header_size
    if not 2 <= header_size <= 100_000 or payload >= len(data):
        raise ValueError("Invalid BGE safetensors header size")
    header = json.loads(data[start:payload])
    weights = {}
    for name, tensor in header.items():
        # Position indices are implicit for a single sequence, and the BGE model
        # uses the final hidden state's CLS token before BERT's optional pooler.
        if name in ("__metadata__", "embeddings.position_ids") or name.startswith("pooler."):
            continue
        begin, end = tensor["data_offsets"]
        shape = tuple(tensor["shape"])
        if (
            tensor["dtype"] != "F32"
            or not 0 <= begin < end <= len(data) - payload
            or end - begin != math.prod(shape) * 4
        ):
            raise ValueError(f"Invalid BGE tensor: {name}")
        weights[name] = np.ndarray(shape, dtype="<f4", buffer=data, offset=payload + begin)
    return weights


def _is_chinese(code: int) -> bool:
    # Match BertNormalizer's CJK ideograph blocks for the pinned tokenizer.
    return (
        0x4E00 <= code <= 0x9FFF
        or 0x3400 <= code <= 0x4DBF
        or 0x20000 <= code <= 0x2A6DF
        or 0x2A700 <= code <= 0x2B73F
        or 0x2B740 <= code <= 0x2B81F
        or 0x2B820 <= code <= 0x2CEAF
        or 0xF900 <= code <= 0xFAFF
        or 0x2F800 <= code <= 0x2FA1F
    )


def _split_punctuation(word: list[str]) -> Iterator[str]:
    text = unicodedata.normalize("NFC", "".join(word))
    start = 0
    for index, char in enumerate(text):
        code = ord(char)
        if (
            33 <= code <= 47
            or 58 <= code <= 64
            or 91 <= code <= 96
            or 123 <= code <= 126
            or unicodedata.category(char).startswith("P")
        ):
            if start < index:
                yield text[start:index]
            yield char
            start = index + 1
    if start < len(text):
        yield text[start:]


def _basic_tokens(text: str) -> Iterator[str]:
    word: list[str] = []
    for char in text:
        category = unicodedata.category(char)
        if char in " \t\n\r" or category == "Zs":
            yield from _split_punctuation(word)
            word.clear()
        elif char != "\ufffd" and not category.startswith("C"):
            if _is_chinese(ord(char)):
                yield from _split_punctuation(word)
                word.clear()
                yield unicodedata.normalize("NFC", char)
            else:
                word.append(char)
    yield from _split_punctuation(word)


def _matmul(left: np.ndarray, right: np.ndarray) -> np.ndarray:
    if _NUMPY_ALREADY_LOADED:
        return np.einsum("...ik,...kj->...ij", left, right, optimize=False)
    return left @ right


class Encoder:
    """Load a verified local snapshot and encode one text at a time on the CPU."""

    def __init__(self, directory: Path):
        contents = _read_verified(directory / "vocab.txt", 109_540, VOCAB_SHA256)
        # The vocabulary contains Unicode line separators as literal pieces.
        words = contents.decode("utf-8").removesuffix("\n").split("\n")
        self._vocab = {
            word: index for index, word in enumerate(words)
        }
        self._weights = _load_weights(directory)

    def _wordpieces(self, text: str) -> Iterator[int]:
        unknown_id = self._vocab["[UNK]"]
        for section in _SPECIAL_TOKEN_PATTERN.split(text):
            if section in _SPECIAL_TOKENS:
                yield self._vocab[section]
                continue
            for word in _basic_tokens(section):
                if len(word) > 100:
                    yield unknown_id
                    continue
                pieces = []
                start = 0
                while start < len(word):
                    for end in range(len(word), start, -1):
                        piece = word[start:end]
                        if start:
                            piece = "##" + piece
                        token_id = self._vocab.get(piece)
                        if token_id is not None:
                            pieces.append(token_id)
                            start = end
                            break
                    else:
                        pieces = [unknown_id]
                        break
                yield from pieces

    def _token_ids(self, text: str, query: bool) -> list[int]:
        if query:
            text = _QUERY_PREFIX + text
        ids = [self._vocab["[CLS]"]]
        ids.extend(islice(self._wordpieces(text), MAX_TOKENS - 2))
        ids.append(self._vocab["[SEP]"])
        return ids

    def _dense(self, states: np.ndarray, name: str) -> np.ndarray:
        return _matmul(states, self._weights[name + ".weight"].T) + self._weights[name + ".bias"]

    def _norm(self, states: np.ndarray, name: str) -> np.ndarray:
        centered = states - states.mean(axis=-1, keepdims=True)
        variance = (centered * centered).mean(axis=-1, keepdims=True)
        normalized = centered / np.sqrt(variance + np.float32(1e-12))
        return normalized * self._weights[name + ".weight"] + self._weights[name + ".bias"]

    def _attention(self, states: np.ndarray, prefix: str) -> np.ndarray:
        shape = (len(states), _HEAD_COUNT, _HEAD_SIZE)
        query, key, value = (
            self._dense(states, prefix + ".self." + projection).reshape(shape).transpose(1, 0, 2)
            for projection in ("query", "key", "value")
        )
        # No padding is needed for a single sequence. All tokens can attend to
        # all other tokens, including the boundary tokens.
        scores = _matmul(query, key.swapaxes(1, 2)) / np.float32(math.sqrt(_HEAD_SIZE))
        scores -= scores.max(axis=-1, keepdims=True)
        np.exp(scores, out=scores)
        scores /= scores.sum(axis=-1, keepdims=True)
        context = _matmul(scores, value).transpose(1, 0, 2).reshape(states.shape)
        output = self._dense(context, prefix + ".output.dense")
        return self._norm(states + output, prefix + ".output.LayerNorm")

    def encode(self, text: str, query: bool = False) -> list[float]:
        """Return a unit-length 512-dimensional embedding for at most 192 tokens."""
        with _INFERENCE_LOCK:
            ids = self._token_ids(text, query)
            states = self._weights["embeddings.word_embeddings.weight"][ids]
            states += self._weights["embeddings.position_embeddings.weight"][:len(ids)]
            states += self._weights["embeddings.token_type_embeddings.weight"][0]
            states = self._norm(states, "embeddings.LayerNorm")
            for index in range(_LAYER_COUNT):
                layer = f"encoder.layer.{index}"
                states = self._attention(states, layer + ".attention")
                hidden = self._dense(states, layer + ".intermediate.dense")
                hidden = hidden * np.float32(0.5) * (
                    np.float32(1) + _ERF(hidden * np.float32(math.sqrt(0.5)))
                )
                output = self._dense(hidden, layer + ".output.dense")
                states = self._norm(states + output, layer + ".output.LayerNorm")
            cls = states[0]
            length = math.sqrt(float((cls * cls).sum()))
            if not math.isfinite(length) or length == 0:
                raise ValueError("BGE produced an invalid embedding")
            return (cls / length).tolist()
