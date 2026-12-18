"""Fetch and verify the model assets before assembling the offline Lite APK."""

import hashlib
from pathlib import Path
import urllib.request


DESTINATION = Path(__file__).resolve().parents[1] / "build" / "subtitle-models"
DOWNLOADS = {
    "paddleocr-det.onnx": (
        "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx/resolve/"
        "e6f4fa85f00e168c862bc462aebca69eef9b3d3d/inference.onnx",
        "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
    ),
    "migan_fp16.tflite": (
        "https://huggingface.co/litert-community/MI-GAN-512-Places2-LiteRT/resolve/"
        "179a35d8e8a518f6253f9c42fc9b412c6438cf7c/migan_fp16.tflite",
        "ef53f8dca69e5ce29629441128322c4d9a0a527b2a043703e0ab497f2463c25f",
    ),
}


def fetch(name, url, checksum):
    final = DESTINATION / name
    if final.is_file():
        with final.open("rb") as model:
            if hashlib.file_digest(model, "sha256").hexdigest() == checksum:
                return
    temporary = final.with_suffix(".part")
    digest = hashlib.sha256()
    try:
        with urllib.request.urlopen(url, timeout=120) as remote, temporary.open("wb") as output:
            while chunk := remote.read(256 * 1024):
                digest.update(chunk)
                output.write(chunk)
        if digest.hexdigest() != checksum:
            raise ValueError(f"SHA-256 validation failed for {name}")
        temporary.replace(final)
    finally:
        temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    DESTINATION.mkdir(parents=True, exist_ok=True)
    for filename, (source, sha256) in DOWNLOADS.items():
        fetch(filename, source, sha256)
    print(f"Verified two offline models in {DESTINATION}")
