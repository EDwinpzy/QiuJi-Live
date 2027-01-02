# -*- coding: utf-8 -*-
"""Window-health recommendation for 88zhibo source lists (never reorders sources)."""
import pathlib
import sys
import unittest
from unittest import mock

BACKEND = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

import proxy  # noqa: E402


class RecommendedSourceTests(unittest.TestCase):
    def test_large_window_beats_unknown_and_tiny_window_even_if_listed_first(self):
        sources = [
            {"source": "q3", "window_ms": 6000},
            {"source": "unknown"},
            {"source": "c6", "window_ms": 32400},
        ]
        self.assertEqual(proxy._recommended_source_id(sources), "c6")

    def test_tier_ordering_and_stable_tie_breaking(self):
        sources = [
            {"source": "tiny", "window_ms": 6000},
            {"source": "small_a", "window_ms": 8000},
            {"source": "small_b", "window_ms": 10000},
            {"source": "unknown", "window_ms": 0},
            {"source": "mid", "window_ms": 12000},
            {"source": "large", "window_ms": 20000},
        ]
        self.assertEqual(proxy._recommended_source_id(sources), "large")
        self.assertEqual(
            proxy._recommended_source_id(sources[1:3]), "small_a")
        self.assertEqual(
            proxy._recommended_source_id([sources[0], sources[3]]), "unknown")

    def test_unknown_window_defaults_to_tier_two(self):
        sources = [
            {"source": "tiny", "window_ms": 4000},
            {"source": "missing"},
            {"source": "zero", "window_ms": 0},
            {"source": "bad", "window_ms": "bad"},
        ]
        self.assertEqual(proxy._recommended_source_id(sources), "missing")

    def test_empty_sources_returns_none(self):
        self.assertIsNone(proxy._recommended_source_id([]))
        self.assertIsNone(proxy._recommended_source_id(None))

    def test_uncached_payload_includes_recommended_source_without_reordering(self):
        links = [
            {"name": "线路Q3", "url": "https://example.test/q3"},
            {"name": "国内线路⑥", "url": "https://example.test/c6"},
        ]
        q3_id = proxy._88z_source_id(links[0])
        c6_id = proxy._88z_source_id(links[1])
        payloads = {
            q3_id: ({"url": "https://cdn/q3.m3u8", "window_ms": 6000}, False),
            c6_id: ({"url": "https://cdn/c6.m3u8", "window_ms": 32400}, False),
        }

        def fake_resolve(_match_id, src, _fresh, _links):
            return payloads[src]

        fake_football_slots = mock.MagicMock()
        fake_football_slots.acquire.return_value = True
        with mock.patch.object(proxy, "_football_stream_slots", fake_football_slots), \
                mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=fake_resolve):
            payload, cached = proxy._resolve_88zhibo_streams_uncached("990010", fresh=True)

        self.assertFalse(cached)
        self.assertEqual(payload["error"], None)
        self.assertEqual([s["source"] for s in payload["sources"]], [q3_id, c6_id])
        self.assertEqual(payload["source"], q3_id)
        self.assertEqual(payload["recommended_source"], c6_id)

    def test_uncached_empty_available_sets_recommended_source_to_none(self):
        fake_football_slots = mock.MagicMock()
        fake_football_slots.acquire.return_value = False
        with mock.patch.object(proxy, "_football_stream_slots", fake_football_slots), \
                mock.patch.object(proxy, "_88z_source_links", return_value=[]):
            payload, cached = proxy._resolve_88zhibo_streams_uncached("990011", fresh=True)
        self.assertFalse(cached)
        self.assertEqual(payload["sources"], [])
        if "recommended_source" in payload:
            self.assertIsNone(payload["recommended_source"])

    def test_single_stream_payload_does_not_add_recommended_source(self):
        url = "https://cdn.example/single.m3u8"
        with mock.patch.object(
            proxy, "_resolve_88zhibo_link",
            return_value=(url, "https://ref.test/embed", "线路A2"),
        ), mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            payload, _cached = proxy.resolve_88zhibo_stream(
                "990012", "a2", fresh=True,
                source_links=[{"name": "线路A2", "url": url}])
        self.assertIsNone(payload.get("error"))
        self.assertNotIn("recommended_source", payload)


if __name__ == "__main__":
    unittest.main()
