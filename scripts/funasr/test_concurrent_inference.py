"""Run against two local test instances using authorized speech fixtures."""
import argparse
import json
import os
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests


def upload(url, path, fields):
    headers = {"Authorization": "Bearer " + os.environ["RIGOUR_ASR_TOKEN"]}
    started = time.monotonic()
    with path.open("rb") as sample:
        response = requests.post(url, headers=headers, files={"file": ("sample", sample)},
                                 data=fields, timeout=(5, 450))
    finished = time.monotonic()
    response.raise_for_status()
    return response.json(), started, finished


def health(url):
    response = requests.get(url + "/health", timeout=5)
    response.raise_for_status()
    return response.json()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--transcription-url", required=True)
    parser.add_argument("--enrollment-url", required=True)
    parser.add_argument("--visit", type=Path, required=True)
    parser.add_argument("--sample", type=Path, required=True)
    args = parser.parse_args()
    for url, role in ((args.transcription_url, "transcription"), (args.enrollment_url, "enrollment")):
        state = health(url)
        if state["role"] != role or state["busy"]:
            raise RuntimeError("A dedicated idle test instance is required for " + role)

    with ThreadPoolExecutor(max_workers=1) as worker:
        future = worker.submit(upload, args.transcription_url + "/v1/transcriptions",
                               args.visit, {"speaker_context": "[]"})
        # Allow the loopback upload to reach the model; verify actual overlap below.
        time.sleep(1)
        registration, enrolled_at, enrolled_end = upload(
            args.enrollment_url + "/v1/voice-profile", args.sample, {})
        transcript, started, finished = future.result()

    # The server's model timer excludes request upload and response transfer. Even
    # assigning all transport overhead to either end must leave enrollment inside.
    inference_seconds = (transcript["processingMs"] - 1) / 1000
    if not (finished - inference_seconds < enrolled_at < enrolled_end < started + inference_seconds):
        raise AssertionError("Enrollment must complete during the actual transcription inference")
    if len(registration["embedding"]) != 192 or registration["speechMs"] < 8000:
        raise AssertionError("Missing valid voice registration features")
    if transcript["durationMs"] < 60_000 or not transcript["segments"] or not transcript["transcript"]:
        raise AssertionError("Long recording must have a completed, non-empty transcription")
    print(json.dumps({"visitAudioMs": transcript["durationMs"], "transcriptChars": len(transcript["transcript"]),
                      "segments": len(transcript["segments"]), "voiceSpeechMs": registration["speechMs"],
                      "voiceStartMs": round((enrolled_at-started)*1000),
                      "voiceFinishMs": round((enrolled_end-started)*1000),
                      "transcriptFinishMs": round((finished-started)*1000)}))


if __name__ == "__main__":
    main()
