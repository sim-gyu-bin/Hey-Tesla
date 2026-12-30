"""JVM E2E에 Android JNI 대신 같은 Silero 모델의 창 단위 상태만 반환한다."""
import struct
import sys

import numpy as np
import sherpa_onnx


def detector(path, silence, threshold):
    config = sherpa_onnx.VadModelConfig()
    config.sample_rate = 16000
    config.num_threads = 1
    silero = config.silero_vad
    silero.model = path
    silero.threshold = threshold
    silero.window_size = 512
    silero.min_speech_duration = 0.096
    silero.min_silence_duration = silence
    silero.max_speech_duration = 12
    return sherpa_onnx.VoiceActivityDetector(config, buffer_size_in_seconds=12)


def main():
    detectors = {b'P': detector(sys.argv[1], 0.640, 0.30), b'S': detector(sys.argv[1], 0.224, 0.50)}
    source, sink = sys.stdin.buffer, sys.stdout.buffer
    sink.write(b'K')
    sink.flush()
    while command := source.read(1):
        if command == b'R':
            for vad in detectors.values():
                vad.reset()
            sink.write(b'K')
        else:
            vad = detectors[command]
            samples = struct.unpack('>512f', source.read(2048))
            vad.accept_waveform(np.asarray(samples, dtype=np.float32))
            sink.write(b'S' if vad.is_speech_detected() else b'Q' if vad.empty() else b'E')
        sink.flush()


if __name__ == '__main__':
    main()
