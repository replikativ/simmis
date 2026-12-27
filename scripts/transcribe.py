#!/usr/bin/env python3
"""Turn speech into text on this computer, with faster-whisper.

Usage: transcribe.py <audio-file> [model]
Prints the text, or nothing for silence. The first use of a model downloads it
(base is about 145 MB)."""
import sys


def main():
    if len(sys.argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    from faster_whisper import WhisperModel
    model = WhisperModel(sys.argv[2] if len(sys.argv) > 2 else "base", device="cpu", compute_type="int8")
    # Fed with its own last words, Whisper can get stuck repeating them.
    segments, _ = model.transcribe(sys.argv[1], beam_size=5, condition_on_previous_text=False)
    # Whisper invents a "Thank you." for silence. It says itself how likely that is.
    print(" ".join(s.text.strip() for s in segments if s.no_speech_prob < 0.6).strip())
    return 0


if __name__ == "__main__":
    sys.exit(main())
