import io
import subprocess
import unittest
from unittest.mock import patch

import numpy as np
import server
from alignment import speech_windows, timed_words, phrases, phrase_turns, join_words, punctuate


class SpeechWindowTest(unittest.TestCase):
    def setUp(self):
        server.app.state.punctuation = lambda text: (text, [])

    def test_ten_ms_tail_never_reaches_model_with_zero_acoustic_frames(self):
        waveform = np.zeros(480160, dtype="<f4")  # 30.010 seconds
        server.app.state.speakers = unittest.mock.Mock()
        server.app.state.speakers.segments.return_value = ([(0, 30010, 0)], [])
        server.app.state.speakers.identify.return_value = 0
        sizes = []

        def recognize(chunk):
            sizes.append(len(chunk))
            if len(chunk) < 400:
                raise IndexError("no acoustic frame")
            return [{"preds": "测试 原文", "timestamp": [[0,1000],[1000,2000]]}]

        server.app.state.asr = recognize
        with patch("server.subprocess.run", return_value=subprocess.CompletedProcess([], 0, waveform.tobytes(), b"")):
            result = server.transcribe_bytes(b"fixture", [])
        self.assertEqual(sizes, [480160, 32160])
        self.assertEqual(result["transcript"], "测试原文")
        self.assertEqual(result["segments"][0]["endMs"], 2000)
        self.assertEqual(result["durationMs"], 30010)

    def test_unknown_and_overlapping_speakers_count_as_voice(self):
        spans = [(200,950,None), (950,1900,-1), (2200,5000,0)]
        self.assertEqual(server.no_speech_ranges(spans,5200), [
            {"startMs":0,"endMs":200}, {"startMs":1900,"endMs":2200}, {"startMs":5000,"endMs":5200}])

    def test_anonymous_local_turn_stays_clip_scoped(self):
        speakers = unittest.mock.Mock()
        def turns(waveform, profiles, clip_turns):
            clip_turns.extend([(0, 2000, 1)])
            return [(0, 2000, None)], []
        speakers.segments.side_effect = turns
        with patch.object(server.app.state, "speakers", speakers, create=True), \
                patch.object(server.app.state, "asr", lambda chunk: [{"preds": "您好", "timestamp": [[400, 900]]}], create=True), \
                patch("server.decode_audio", return_value=np.zeros(32000)):
            with patch("server.no_speech_ranges") as measure:
                result = server.transcribe_bytes(b"fixture", [], include_voice_activity=False)
            measure.assert_not_called()
            self.assertIsNone(result["noSpeechRanges"])
            self.assertEqual(result["transcript"], "您好")
            row = result["segments"][0]
        self.assertIsNone(row["speakerId"])
        self.assertEqual(row["localSpeakerId"], 1)

    def test_no_identities_skips_per_phrase_embedding(self):
        with patch.object(server.app.state, "speakers", create=True) as speakers:
            self.assertIsNone(server.phrase_speaker(np.zeros(32000), 0, 2000, [(0, 2000, None)], []))
            speakers.identify.assert_not_called()

    def test_no_speech_does_not_call_recognizer_or_invent_text(self):
        server.app.state.speakers = unittest.mock.Mock()
        server.app.state.speakers.segments.return_value = ([], [])
        with patch.object(server.app.state, "asr", create=True) as model, patch("server.subprocess.run", return_value=subprocess.CompletedProcess([], 0, np.zeros(16000, dtype="<f4").tobytes(), b"")):
            result = server.transcribe_bytes(b"fixture", [])
        self.assertEqual(result["noSpeechRanges"], [{"startMs": 0, "endMs": 1000}])
        model.assert_not_called()
        self.assertEqual(result["transcript"], "")
        self.assertEqual(result["segments"], [])

    def test_phrase_crossing_overlap_is_not_assigned_to_the_louder_person(self):
        server.app.state.speakers = unittest.mock.Mock()
        server.app.state.speakers.segments.return_value = ([(0,1000,0),(1000,2000,server.OVERLAP),(2000,3000,1)], [])
        server.app.state.asr = lambda chunk: [{"preds":"同时讲话", "timestamp":[[500,2500]]}]
        with patch("server.decode_audio",return_value=np.zeros(48000)):
            result = server.transcribe_bytes(b"fixture",[])
        self.assertIsNone(result["segments"][0]["speakerId"])
        server.app.state.speakers.identify.assert_not_called()

    def test_single_unclustered_voice_gets_an_acoustic_match_instead_of_an_overlap_veto(self):
        server.app.state.speakers = unittest.mock.Mock()
        profiles = [{"id": 0, "embedding": [1.0] + [0.0] * 191}]
        server.app.state.speakers.segments.return_value = ([(0,3000,None)], profiles)
        server.app.state.speakers.identify.return_value = 0
        server.app.state.asr = lambda chunk: [{"preds":"你好", "timestamp":[[500,2500]]}]
        with patch("server.decode_audio", return_value=np.zeros(48000)):
            result = server.transcribe_bytes(b"fixture", [])
        self.assertEqual(result["segments"][0]["speakerId"], 0)
        server.app.state.speakers.identify.assert_called_once()

    def test_a_phrase_with_two_substantial_turns_is_not_given_to_one_speaker(self):
        server.app.state.speakers = unittest.mock.Mock()
        server.app.state.speakers.segments.return_value = ([(0,1500,0),(1500,3000,1)], [])
        server.app.state.asr = lambda chunk: [{"preds":"你好", "timestamp":[[500,2500]]}]
        with patch("server.decode_audio", return_value=np.zeros(48000)):
            result = server.transcribe_bytes(b"fixture", [])
        self.assertIsNone(result["segments"][0]["speakerId"])
        server.app.state.speakers.identify.assert_not_called()

    def test_short_reply_uses_only_audio_inside_one_clean_turn_for_a_second_match(self):
        speakers = server.app.state.speakers = unittest.mock.Mock()
        speakers.identify.side_effect = [None, 0]
        wave = np.arange(80000)
        spans = [(0,1000,1),(1000,3300,None),(3300,5000,server.OVERLAP)]
        self.assertEqual(server.phrase_speaker(wave,1200,1750,spans,[{}]),0)
        direct, context = speakers.identify.call_args_list
        np.testing.assert_array_equal(direct.args[0], wave[1200*16:1750*16])
        np.testing.assert_array_equal(context.args[0], wave[1000*16:3300*16])

    def test_short_reply_cannot_borrow_a_different_speakers_words(self):
        speakers = server.app.state.speakers = unittest.mock.Mock()
        wave = np.zeros(64000)
        speakers.identify.return_value = None
        self.assertIsNone(server.phrase_speaker(wave,1400,1900,[(0,1600,None),(1600,4000,None)],[{}]))
        self.assertEqual(speakers.identify.call_count,1)
        speakers.identify.side_effect = [None,1]
        self.assertIsNone(server.phrase_speaker(wave,1400,1900,[(0,4000,0)],[{}]))
        self.assertEqual(speakers.identify.call_count,3)

    def test_speaker_boundary_does_not_cut_a_word_or_recognize_audio_twice(self):
        windows = list(speech_windows([(0,9380,0),(9380,9970,None),(9970,34000,1)],34000))
        self.assertEqual(windows, [(0,30000,0,32000),(30000,34000,28000,34000)])
        left = timed_words([{"preds":"张 松 下", "timestamp":[[29000,29500],[29500,30100],[30100,30500]]}],0,0,30000,34000)
        right = timed_words([{"preds":"张 松 下", "timestamp":[[1000,1500],[1500,2100],[2100,2500]]}],28000,30000,34000,34000)
        self.assertEqual(join_words([w[2] for w in left+right]), "张松下")

    def test_missing_timestamps_fail_instead_of_guessing_speaker_from_text(self):
        with self.assertRaisesRegex(ValueError, "ASR_TIMESTAMP_INVALID"):
            timed_words([{"preds":"你好 我叫张松"}],0,0,1000,1000)

    def test_phrase_boundaries_preserve_all_words_and_english_spacing(self):
        words=[(0,200,"你好"),(400,900,"张松"),(900,3000,"欢迎"),(3000,3500,"来"),(3500,4000,"CLUB")]
        grouped=phrases(words)
        self.assertEqual([w for phrase in grouped for w in phrase], words)
        self.assertEqual(join_words(["欢迎","来","Happy","CLUB"]),"欢迎来Happy CLUB")

    def test_a_reply_in_one_punctuation_phrase_keeps_each_turns_words(self):
        words = [(300,650,"请"), (650,1400,"稍等"), (1400,1750,"好"), (1750,2000,"的")]
        self.assertEqual(list(phrase_turns(words, [(0,1400,0), (1400,2200,1)])), [[words[:2], words[2:]]])
        crossing = [(800,1700,"稍等")]
        self.assertEqual(list(phrase_turns(crossing, [(0,1000,0),(1000,1500,server.OVERLAP),(1500,2200,1)])), [[crossing]])

    def test_unresolved_turns_keep_one_readable_phrase(self):
        server.app.state.speakers = unittest.mock.Mock()
        server.app.state.speakers.segments.return_value = ([(0,600,None),(600,1000,server.OVERLAP)], [])
        server.app.state.speakers.identify.return_value = None
        server.app.state.asr = lambda chunk: [{"preds":"你 好", "timestamp":[[100,580],[580,900]]}]
        with patch("server.decode_audio", return_value=np.zeros(16000)):
            result = server.transcribe_bytes(b"fixture", [])
        self.assertEqual(result["segments"], [{"startMs":100, "endMs":900, "text":"你好", "speakerId":None}])

    def test_punctuation_cannot_rewrite_names_or_add_content(self):
        words=[(0,400,"你好"),(400,1600,"张松")]
        self.assertEqual(punctuate(words,lambda text:("你好，张松。",[])),
                         [[0,400,"你好，"],[400,1600,"张松。"]])
        with self.assertRaisesRegex(ValueError,"ASR_PUNCTUATION_CHANGED_TEXT"):
            punctuate(words,lambda text:("你好，张三。",[]))


class InferenceIsolationTest(unittest.IsolatedAsyncioTestCase):
    async def test_each_process_exposes_only_its_job_and_owns_its_models(self):
        self.assertIn("/v1/transcriptions", {r.path for r in server.app.routes})
        self.assertNotIn("/v1/voice-profile", {r.path for r in server.app.routes})
        self.assertEqual({r.path for r in server.enrollment_app.routes}, {"/health", "/v1/voice-profile"})
        with patch.dict("os.environ", {"RIGOUR_ASR_MODELS": "/fixtures", "RIGOUR_ASR_TOKEN": "a"*32}), \
                patch("server.SpeakerDiarizer", side_effect=[object(), object(), object()]), \
                patch("funasr_onnx.Paraformer") as asr, patch("funasr_onnx.CT_Transformer") as punctuation:
            async with server.enrollment_app.router.lifespan_context(server.enrollment_app):
                asr.assert_not_called()
                punctuation.assert_not_called()
                async with server.app.router.lifespan_context(server.app):
                    self.assertIsNot(server.app.state.speakers, server.enrollment_app.state.speakers)
                    with server.app.state.slot:
                        self.assertFalse(server.enrollment_app.state.slot.locked())
                        activity = unittest.mock.Mock()
                        activity.speech_turns.return_value = [(0, 1000, None)]
                        with patch.object(server.app.state, "activity_model", activity), \
                                patch("server.decode_audio", return_value=np.zeros(16000)):
                            response = server.transcribe(server.UploadFile(io.BytesIO(b"audio")), "[]", True)
                        self.assertEqual(response, {"durationMs": 1000, "noSpeechRanges": []})
                        with self.assertRaises(server.HTTPException) as busy:
                            server.transcribe(None, "[]")
                        self.assertEqual((busy.exception.status_code, busy.exception.detail), (429, "ASR_BUSY"))
                    with server.enrollment_app.state.slot:
                        self.assertFalse(server.app.state.slot.locked())
                        with self.assertRaises(server.HTTPException) as busy:
                            server.voice_profile(None)
                        self.assertEqual((busy.exception.status_code, busy.exception.detail), (429, "ASR_BUSY"))
                    asr.assert_called_once()
                    punctuation.assert_called_once()


class DecoderFailureTest(unittest.TestCase):
    def test_operational_errors_are_retryable_and_corrupt_input_is_terminal(self):
        for failure, expected in [
            (FileNotFoundError("ffmpeg"), (503, "AUDIO_DECODER_UNAVAILABLE")),
            (subprocess.TimeoutExpired("ffmpeg", 30), (503, "AUDIO_DECODER_UNAVAILABLE")),
            (subprocess.CalledProcessError(-9,"ffmpeg"), (503, "AUDIO_DECODER_UNAVAILABLE")),
            (subprocess.CalledProcessError(1,"ffmpeg",stderr=b"Cannot allocate memory"), (503, "AUDIO_DECODER_UNAVAILABLE")),
            (subprocess.CalledProcessError(1,"ffmpeg",stderr=b"Invalid data found when processing input"), (422, "AUDIO_INVALID_MEDIA")),
        ]:
            with self.subTest(failure=failure), patch("server.subprocess.run",side_effect=failure):
                with self.assertRaises(server.HTTPException) as caught:
                    server.decode_audio(b"recording")
                self.assertEqual((caught.exception.status_code,caught.exception.detail),expected)


class VoiceEnrollmentTest(unittest.TestCase):
    def setUp(self):
        server.enrollment_app.state.speakers = unittest.mock.Mock()
        self.waveform = np.zeros(20 * 16000, dtype="<f4")

    def test_single_speaker_returns_only_features_and_quality(self):
        features = [1.0] + [0.0] * 191
        server.enrollment_app.state.speakers.segments.return_value = ([(0, 12000, 0)], [{"id": 0, "embedding": features}])
        server.enrollment_app.state.speakers.embedding.return_value = np.asarray(features)
        result = server.enrollment(self.waveform)
        halves = [call.args[0] for call in server.enrollment_app.state.speakers.embedding.call_args_list]
        self.assertEqual([len(h) for h in halves], [96000, 96000])
        self.assertFalse(np.shares_memory(*halves))
        self.assertEqual(result["embedding"], features)
        self.assertEqual(result["speechMs"], 12000)
        self.assertEqual(set(result), {"model", "embedding", "speechMs"})

    def test_short_silent_or_multiple_speakers_require_another_recording(self):
        with self.assertRaises(server.HTTPException) as short:
            server.enrollment(self.waveform[:16000])
        self.assertEqual(short.exception.detail, "VOICE_DURATION")
        for spans, profiles, reason in [([], [], "VOICE_TOO_LITTLE_SPEECH"),
                ([(0, 6000, 0)], [{"id": 0}], "VOICE_TOO_LITTLE_SPEECH"),
                ([(0, 12000, 0), (12000, 18000, 1)], [{"id": 0}, {"id": 1}], "VOICE_MULTIPLE")]:
            server.enrollment_app.state.speakers.segments.return_value = (spans, profiles)
            with self.assertRaises(server.HTTPException) as error:
                server.enrollment(self.waveform)
            self.assertEqual(error.exception.detail, reason)

    def test_inconsistent_halves_of_one_recording_request_another_sample(self):
        server.enrollment_app.state.speakers.segments.return_value = ([(0, 16000, 0)], [{"id": 0}])
        server.enrollment_app.state.speakers.embedding.side_effect = np.eye(192)[:2]
        with self.assertRaises(server.HTTPException) as error:
            server.enrollment(self.waveform)
        self.assertEqual(error.exception.detail, "VOICE_INCONSISTENT")


if __name__ == "__main__":
    unittest.main()
