#!/usr/bin/env python3
"""B5 section-5 A6 driver timing tests (behavioral RED first).

Current B4 console_marker_time/marker_duration use seconds-of-day parsing, which:
  (a) returns timestamp 0 for prefix-less marker lines (must not), and
  (b) computes a NEGATIVE duration across midnight rollover (23:59:59 -> 00:00:01).
B5 requires monotonic first-seen timestamps with polling tolerance, prefix-less lines
never becoming zero, explicit midnight handling, and start<=parse-end<=fixture-end order.
These tests compile against current B4 helpers and fail behaviorally.
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__)))
import live_verify as lv  # noqa: E402


class B5A6TimingTest(unittest.TestCase):
    def test_prefix_less_marker_line_must_not_be_zero(self):
        # B5: a marker on a console line with NO [HH:MM:SS] prefix must not become 0.
        # None (timestamp unknown from that line) is acceptable; zero is not.
        line = "loading trigger 'on load'"  # no timestamp prefix
        result = lv.console_marker_time(line, "loading trigger")
        self.assertNotEqual(0, result, "prefix-less marker line became timestamp zero")

    def test_midnight_rollover_duration_not_negative(self):
        # B5: 23:59:59 -> 00:00:01 next day must be +2s, not negative.
        start = lv.console_marker_time("[23:59:59] [T/INFO]: loading trigger 'on load'",
                                       "loading trigger")
        end = lv.console_marker_time("[00:00:01] [T/INFO]: evoslabs-long-load-end",
                                     "evoslabs-long-load-end")
        duration = lv.marker_duration(start, end)
        self.assertIsNotNone(duration)
        self.assertGreaterEqual(duration, 0,
                                "midnight rollover produced negative duration %s" % duration)
        self.assertEqual(2, duration, "midnight rollover should be +2s, got %s" % duration)

    def test_marker_ordering_start_le_parse_end_le_fixture_end(self):
        # B5: enforce start <= parse-end <= fixture-end within tolerance.
        # Current helpers have no ordering check -> expect a helper to exist (RED).
        self.assertTrue(hasattr(lv, "markers_in_order"),
                        "missing markers_in_order ordering helper")


    def test_marker_ordering_start_le_parse_end_le_fixture_end(self):
        # B5: enforce start <= parse-end <= fixture-end within tolerance.
        self.assertTrue(hasattr(lv, "markers_in_order"),
                        "missing markers_in_order ordering helper")
        self.assertTrue(lv.markers_in_order([100.0, 105.0, 110.0]))
        self.assertFalse(lv.markers_in_order([110.0, 105.0, 100.0]),
                         "out-of-order markers must be rejected")
        self.assertFalse(lv.markers_in_order([100.0, None, 110.0]),
                         "missing marker time must fail ordering")
        # Within tolerance is accepted.
        self.assertTrue(lv.markers_in_order([100.0, 100.5], tolerance_s=1.0))

    def test_marker_tracker_monotonic_first_seen(self):
        # B5 primary mechanism: monotonic first-seen, immune to prefix-less/midnight.
        now = [1000.0]
        tracker = lv.MarkerTracker(clock=lambda: now[0], tolerance_s=1.0)
        # Prefix-less line: observe records monotonic time, never zero.
        seen = tracker.observe("loading trigger 'on load'", "loading trigger")
        self.assertEqual(1000.0, seen)
        self.assertNotEqual(0, seen)
        # Re-observing does not overwrite the FIRST-seen time.
        now[0] = 1005.0
        tracker.observe("[00:00:01] loading trigger 'on load'", "loading trigger")
        self.assertEqual(1000.0, tracker.first_seen("loading trigger"))
        # Completion observed later; duration is monotonic and positive.
        now[0] = 1020.0
        tracker.observe("evoslabs-long-load-end", "evoslabs-long-load-end")
        self.assertEqual(20.0, tracker.duration("loading trigger",
                                                "evoslabs-long-load-end"))
        # Ordering holds.
        self.assertTrue(tracker.in_order("loading trigger", "evoslabs-long-load-end"))
        # Missing marker -> duration None (BLOCKED), never derived from results.
        self.assertIsNone(tracker.duration("loading trigger", "missing-marker"))

    def test_marker_tracker_midnight_immune(self):
        # Monotonic clock never wraps, so a 'midnight' wall-clock rollover is irrelevant.
        now = [50000.0]
        tracker = lv.MarkerTracker(clock=lambda: now[0])
        tracker.observe("[23:59:59] loading trigger", "loading trigger")
        now[0] = 50002.0  # +2s monotonic (wall clock might read 00:00:01 next day)
        tracker.observe("[00:00:01] evoslabs-long-load-end", "evoslabs-long-load-end")
        self.assertEqual(2.0, tracker.duration("loading trigger",
                                               "evoslabs-long-load-end"))


if __name__ == "__main__":
    unittest.main()
