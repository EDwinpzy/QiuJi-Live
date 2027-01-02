"""Relay preserves upstream playlist start tags without injecting artificial edge offsets."""
import pathlib
import sys
import unittest
from unittest import mock

BACKEND = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))
import proxy  # noqa: E402


class _FakeResp:
    def __init__(self, body):
        self.status = 200
        self.data = body
        self.headers = {"Content-Type": "application/vnd.apple.mpegurl"}

    def close(self):
        pass

    def release_conn(self):
        pass


class HlsStartTagPreservationTests(unittest.TestCase):
    def setUp(self):
        self._cache = proxy.RELAY_CACHE.copy()
        proxy.RELAY_CACHE.clear()

    def tearDown(self):
        proxy.RELAY_CACHE.clear()
        proxy.RELAY_CACHE.update(self._cache)

    def test_relay_does_not_inject_extreme_edge_start_tag(self):
        manifest = (
            b"#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:10\n"
            b"#EXTINF:5.4,\nseg-10.ts\n"
        )
        url = "https://cdn.example/live/index.m3u8"
        with mock.patch.object(proxy, "_open_upstream", return_value=(_FakeResp(manifest), url)), \
                mock.patch.object(proxy, "_remember_manifest"):
            status, _, body, _, is_m3u8 = proxy.relay_url(url, "https://ref.example/")
        self.assertEqual(status, 200)
        self.assertTrue(is_m3u8)
        self.assertNotIn("#EXT-X-START:", body.decode("utf-8"))

    def test_upstream_supplied_start_tag_is_preserved(self):
        manifest = (
            b"#EXTM3U\n#EXT-X-START:TIME-OFFSET=-6,PRECISE=NO\n#EXT-X-TARGETDURATION:6\n"
            b"#EXTINF:5.4,\na.ts\n"
        )
        url = "https://cdn.example/live/index.m3u8"
        with mock.patch.object(proxy, "_open_upstream", return_value=(_FakeResp(manifest), url)), \
                mock.patch.object(proxy, "_remember_manifest"):
            body = proxy.relay_url(url, "https://ref.example/")[2]
        self.assertIn("TIME-OFFSET=-6", body.decode("utf-8"))


if __name__ == "__main__":
    unittest.main()
