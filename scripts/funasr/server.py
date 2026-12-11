"""Private, bounded CPU speech inference. Business state stays in Sales/CRM."""
import hmac
import json
import os
import resource
import subprocess
import tempfile
import threading
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path

import numpy as np
from fastapi import FastAPI, File, HTTPException, Request, UploadFile, Form
from fastapi.responses import JSONResponse
from speakers import SpeakerDiarizer, validate_profiles, normalized, confident_match, OVERLAP, MODEL as SPEAKER_MODEL
from alignment import speech_windows, timed_words, phrase_turns, join_words, punctuate

MAX_BYTES = 26_214_400
SAMPLE_RATE = 16_000
MAX_SECONDS = 601
MODEL_NAME = "paraformer-large-zh-timestamp-int8"
MAX_ENROLLMENT_BYTES = 2_097_152
MAX_SPEAKER_CONTEXT = 950_000


def inference_app(role, file_limit):
    @asynccontextmanager
    async def lifespan(service: FastAPI):
        token = os.environ.get("RIGOUR_ASR_TOKEN", "")
        if len(token) < 32:
            raise RuntimeError("RIGOUR_ASR_TOKEN must be configured")
        directory = Path(os.environ["RIGOUR_ASR_MODELS"])
        service.state.token = token
        service.state.slot = threading.Lock()
        service.state.speakers = SpeakerDiarizer(directory / "speaker")
        if role == "transcription":
            # Each model instance has its own native inference state.
            service.state.activity_slot = threading.Lock()
            service.state.activity_model = SpeakerDiarizer(directory / "speaker")
            from funasr_onnx import Paraformer, CT_Transformer
            service.state.asr = Paraformer(str(directory / "asr"), quantize=True,
                                           batch_size=1, intra_op_num_threads=2)
            service.state.punctuation = CT_Transformer(str(directory / "punctuation"), quantize=True,
                                                       intra_op_num_threads=1)
        yield

    service = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @service.middleware("http")
    async def authorize(request: Request, call_next):
        if request.url.path != "/health":
            supplied = request.headers.get("authorization", "")
            if not hmac.compare_digest(supplied, "Bearer " + service.state.token):
                return JSONResponse({"detail": "UNAUTHORIZED"}, status_code=401)
            size = request.headers.get("content-length", "")
            context_limit = MAX_SPEAKER_CONTEXT if role == "transcription" else 0
            if not size.isdigit() or int(size) > file_limit + context_limit + 65_536:
                return JSONResponse({"detail": "AUDIO_SIZE_LIMIT"}, status_code=413)
        return await call_next(request)

    @service.get("/health")
    def health():
        return {"status": "UP", "role": role, "busy": service.state.slot.locked(),
                "model": MODEL_NAME if role == "transcription" else SPEAKER_MODEL,
                "speakerModel": SPEAKER_MODEL}

    return service


app = inference_app("transcription", MAX_BYTES)
enrollment_app = inference_app("enrollment", MAX_ENROLLMENT_BYTES)


def decode_audio(payload: bytes, maximum=600_999):
    with tempfile.TemporaryDirectory(prefix="rigour-asr-") as directory:
        audio = Path(directory) / "audio"
        audio.write_bytes(payload)
        try:
            decoded = subprocess.run([
                "ffmpeg", "-nostdin", "-v", "error", "-threads", "1", "-i", str(audio),
                "-t", str(maximum / 1000 + 0.001), "-ac", "1", "-ar", str(SAMPLE_RATE),
                "-f", "f32le", "pipe:1"], capture_output=True, timeout=30, check=True)
        except subprocess.CalledProcessError as error:
            # An input error is terminal. A killed or malfunctioning decoder can recover on retry.
            diagnostic = (error.stderr or b"").lower()
            if error.returncode > 0 and any(message in diagnostic for message in (
                    b"invalid data found when processing input", b"does not contain any stream",
                    b"moov atom not found")):
                raise HTTPException(422, "AUDIO_INVALID_MEDIA") from error
            raise HTTPException(503, "AUDIO_DECODER_UNAVAILABLE") from error
        except (subprocess.TimeoutExpired, OSError) as error:
            raise HTTPException(503, "AUDIO_DECODER_UNAVAILABLE") from error
    waveform = np.frombuffer(decoded.stdout, dtype="<f4")
    duration_ms = round(len(waveform) * 1000 / SAMPLE_RATE)
    if not 0 < duration_ms <= maximum:
        raise HTTPException(422, "AUDIO_DURATION_LIMIT")
    return waveform


def phrase_speaker(waveform, start, end, spans, profiles):
    if not profiles:
        return None
    duration = end - start
    coverage = {}
    enclosing = None
    for left, right, identity in spans:
        if left <= start and end <= right and identity != OVERLAP:
            enclosing = (left, right, identity)
        covered = min(end, right) - max(start, left)
        if covered > 0 and identity is not None:
            coverage[identity] = coverage.get(identity, 0) + covered
    if coverage.pop(OVERLAP, 0) >= min(200, duration * 0.2):
        return None
    if sum(ms >= max(200, duration * 0.2) for ms in coverage.values()) > 1:
        return None
    interior = next((who for who, ms in coverage.items() if ms >= duration * 0.8), None)
    recognized = app.state.speakers.identify(waveform[start*16:end*16], profiles, interior)
    if recognized is not None or enclosing is None or duration >= 2500:
        return recognized
    # A short reply may have enough clean speech around it, inside the same turn.
    left, right, identity = enclosing
    width = min(3000, right - left)
    if width < max(1500, duration + 500):
        return None
    begin = max(left, min((start + end - width) // 2, right - width))
    context = app.state.speakers.identify(waveform[begin*16:(begin+width)*16], profiles)
    return context if identity is None or context == identity else None


def no_speech_ranges(spans, duration_ms):
    # Raw diarization turns are disjoint and include anonymous and overlapping voices.
    no_speech = []
    cursor = 0
    for start, end, _ in spans:
        if cursor < start:
            no_speech.append({"startMs": cursor, "endMs": start})
        cursor = end
    if cursor < duration_ms:
        no_speech.append({"startMs": cursor, "endMs": duration_ms})
    return no_speech


def transcribe_bytes(payload: bytes, profiles, include_voice_activity=True):
    started = time.perf_counter()
    waveform = decode_audio(payload)
    duration_ms = round(len(waveform) / 16)
    clip_turns = []
    spans, updated_profiles = app.state.speakers.segments(waveform, profiles, clip_turns)
    no_speech = no_speech_ranges(spans, duration_ms) if include_voice_activity else None
    words = []
    for begin, finish, left, right in speech_windows(spans, duration_ms):
        chunk = waveform[left*16:right*16]
        if len(chunk) < 400:
            continue
        for start, end, word in timed_words(app.state.asr(chunk), left, begin, finish, duration_ms):
            if words:
                # Adjacent contextual windows can disagree slightly on word timing.
                if start < words[-1][1] and word == words[-1][2]:
                    continue
                start = max(start, words[-1][1])
            if end > start:
                words.append((start, end, word))
    segments = []
    for phrase in phrase_turns(punctuate(words, app.state.punctuation), spans):
        for index, turn in enumerate(phrase):
            start, end = turn[0][0], turn[-1][1]
            speaker = phrase_speaker(waveform, start, end, spans, updated_profiles)
            local = None if speaker is not None else next((int(label) for left, right, label in clip_turns
                    if label is not None and label >= 0 and left <= start and end <= right), None)
            text = join_words([w[2] for w in turn])
            if (segments and (speaker is not None or index > 0) and segments[-1]["speakerId"] == speaker
                    and segments[-1].get("localSpeakerId") == local
                    and start-segments[-1]["endMs"] < 500 and end-segments[-1]["startMs"] <= 15000):
                segments[-1]["endMs"] = end
                segments[-1]["text"] = join_words([segments[-1]["text"], text])
            else:
                segment = {"startMs": start, "endMs": end, "text": text, "speakerId": speaker}
                if local is not None:
                    segment["localSpeakerId"] = local
                segments.append(segment)
    return {"requestId": str(uuid.uuid4()), "model": MODEL_NAME,
            "transcript": "\n".join(item["text"] for item in segments),
            "segments": segments, "durationMs": duration_ms, "noSpeechRanges": no_speech,
            "speakerModel": SPEAKER_MODEL, "speakerProfiles": updated_profiles,
            "processingMs": round((time.perf_counter() - started) * 1000),
            "peakRssMb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024, 1)}


@app.post("/v1/transcriptions")
def transcribe(file: UploadFile = File(...), speaker_context: str = Form(...), activity_only: bool = Form(False),
               include_voice_activity: bool = Form(True)):
    try:
        if len(speaker_context) > MAX_SPEAKER_CONTEXT:
            raise ValueError("SPEAKER_CONTEXT_INVALID")
        profiles = validate_profiles(json.loads(speaker_context))
    except (ValueError, TypeError, AttributeError):
        raise HTTPException(422, "SPEAKER_CONTEXT_INVALID")
    slot = app.state.activity_slot if activity_only is True else app.state.slot
    if not slot.acquire(blocking=False):
        raise HTTPException(429, "ASR_BUSY")
    try:
        payload = file.file.read(MAX_BYTES + 1)
        if not payload or len(payload) > MAX_BYTES:
            raise HTTPException(413, "AUDIO_SIZE_LIMIT")
        if activity_only is True:
            waveform = decode_audio(payload)
            duration_ms = round(len(waveform) / 16)
            spans = app.state.activity_model.speech_turns(waveform)
            return {"durationMs": duration_ms, "noSpeechRanges": no_speech_ranges(spans, duration_ms)}
        return transcribe_bytes(payload, profiles, include_voice_activity is not False)
    finally:
        file.file.close()
        slot.release()


def enrollment(waveform):
    duration = round(len(waveform) / 16)
    if not 15_000 <= duration <= 60_000:
        raise HTTPException(422, "VOICE_DURATION")
    spans, profiles = enrollment_app.state.speakers.segments(waveform, [])
    own = [(start, end) for start, end, identity in spans if identity == 0]
    speech = sum(end-start for start, end in own)
    total = sum(end-start for start, end, _ in spans)
    if len(profiles) > 1 or (speech >= 8000 and speech < total * 0.9):
        raise HTTPException(422, "VOICE_MULTIPLE")
    if len(profiles) != 1 or speech < 8000:
        raise HTTPException(422, "VOICE_TOO_LITTLE_SPEECH")
    # Verify two non-overlapping portions of actual speech from the single recording.
    clean = np.concatenate([waveform[start*16:end*16] for start, end in own])
    middle = len(clean) // 2
    first = enrollment_app.state.speakers.embedding(clean[:middle])
    second = enrollment_app.state.speakers.embedding(clean[middle:])
    if first is None or second is None or confident_match(second, [{"id": 0, "embedding": first}]) is None:
        raise HTTPException(422, "VOICE_INCONSISTENT")
    return {"model": SPEAKER_MODEL, "embedding": normalized(first + second).tolist(), "speechMs": speech}


@enrollment_app.post("/v1/voice-profile")
def voice_profile(file: UploadFile = File(...)):
    if not enrollment_app.state.slot.acquire(blocking=False):
        raise HTTPException(429, "ASR_BUSY")
    try:
        payload = file.file.read(MAX_ENROLLMENT_BYTES + 1)
        if not payload or len(payload) > MAX_ENROLLMENT_BYTES:
            raise HTTPException(413, "AUDIO_SIZE_LIMIT")
        return enrollment(decode_audio(payload, 60_000))
    finally:
        file.file.close()
        enrollment_app.state.slot.release()
