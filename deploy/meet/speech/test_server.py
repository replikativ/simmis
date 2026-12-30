"""python -m unittest, with numpy only: how speech is cut into sentences. The detector here is told what is speech."""
import sys, types, unittest

import numpy as np

sys.modules.setdefault("transcribe_cpp", types.ModuleType("transcribe_cpp"))
sys.modules.setdefault("av", types.ModuleType("av"))
try:
    import websockets  # noqa: F401
except ImportError:
    for name in ("websockets", "websockets.asyncio", "websockets.asyncio.server", "websockets.exceptions"):
        sys.modules[name] = types.ModuleType(name)
    sys.modules["websockets.asyncio.server"].serve = None
    sys.modules["websockets.exceptions"].ConnectionClosed = Exception
from server import FRAME, RATE, Sentences


def cut(*parts, end=False, piece=24000):
    """Speech of (seconds, value) with value 0 for silence. Answers the (seconds, values heard) of each sentence."""
    sound = np.concatenate([np.full(int(s * RATE), v, np.float32) for s, v in parts])
    one = Sentences(lambda x: [float(f.mean() > 0) for f in x.reshape(-1, FRAME)])
    found = [f for o in range(0, len(sound), piece) for f in one.feed(sound[o:o + piece])]
    if end:
        found += one.end()
    begins = sum(isinstance(f, str) for f in found)
    pieces = [f and f[1] for f in found if not isinstance(f, str)]
    return begins, [None if p is None else (len(p) / RATE, sorted(set(np.unique(p)) - {0})) for p in pieces]


V = [np.float32(x) for x in (0.25, 0.5, 0.75)]


class Cutting(unittest.TestCase):
    def test_a_pause_ends_a_sentence_and_nothing_is_lost(self):
        for piece in (320, 24000, 100000):
            begins, found = cut((2, 0), (3, V[0]), (1, 0), (2, V[1]), (1, 0), piece=piece)
            self.assertEqual([[V[0]], [V[1]]], [v for _, v in found])
            self.assertEqual(2, begins)
            # With half a second from before it, and a bit from after it
            self.assertAlmostEqual(3.7, found[0][0], delta=0.07)

    def test_a_short_pause_does_not_end_a_short_sentence(self):
        self.assertEqual([[V[0], V[1]]], [v for _, v in cut((1, 0), (3, V[0]), (.4, 0), (2, V[1]), (1, 0))[1]])

    def test_a_short_pause_ends_a_long_one(self):
        self.assertEqual([[V[0]], [V[1]]], [v for _, v in cut((1, 0), (11, V[0]), (.4, 0), (2, V[1]), (1, 0))[1]])

    def test_who_never_pauses_is_cut_between_words(self):
        begins, found = cut((1, 0), (15, V[0]), (.16, 0), (15, V[1]), (1, 0))
        self.assertEqual(([[V[0]], [V[1]]], 2), ([v for _, v in found], begins))
        _, found = cut((1, 0), (60, V[0]), (1, 0))
        self.assertTrue(all(s <= 25 for s, _ in found))
        self.assertAlmostEqual(60.7, sum(s for s, _ in found), delta=0.1)

    def test_a_click_is_no_sentence(self):
        self.assertEqual([None], cut((1, 0), (.1, V[0]), (2, 0))[1])

    def test_who_stops_sending_sound_is_heard(self):
        self.assertEqual([[V[0]]], [v for _, v in cut((1, 0), (2, V[0]), end=True)[1]])

    def test_a_sentence_says_when_it_began(self):
        sound = np.concatenate([np.full(int(s * RATE), v, np.float32) for s, v in ((70, 0), (3, V[0]), (40, 0), (2, V[1]), (1, 0))])
        one = Sentences(lambda x: [float(f.mean() > 0) for f in x.reshape(-1, FRAME)])
        begun = [f[0] for o in range(0, len(sound), 160000) for f in one.feed(sound[o:o + 160000]) if isinstance(f, tuple)]
        self.assertEqual([70, 113], [round(b) for b in begun])

    def test_silence_is_not_kept(self):
        one = Sentences(lambda x: [0.0] * (len(x) // FRAME))
        list(one.feed(np.zeros(60 * RATE, np.float32)))
        self.assertLess(len(one.sound), RATE)


if __name__ == "__main__":
    unittest.main()
