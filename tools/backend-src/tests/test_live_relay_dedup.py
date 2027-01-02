# -*- coding: utf-8 -*-
"""In-flight segment single-flight, prefetch budget, and HLS window hint tests."""
import http.client
import http.server
import pathlib
import sys
import threading
import time
import urllib.parse
import unittest
from unittest import mock

BACKEND = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

import proxy  # noqa: E402


class _Origin:
    """Gated local HTTP origin that records per-path request counts and ranges."""

    def __init__(self, routes):
        self.routes = routes
        self.lock = threading.Lock()
        self.requests = []
        self.segment_requests = 0
        owner = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                with owner.lock:
                    owner.requests.append((self.path, self.headers.get("Range")))
                    if ".m3u8" not in self.path:
                        owner.segment_requests += 1
                spec = owner.routes.get(self.path)
                if spec is None:
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                body = spec["body"]
                status = spec.get("status", 200)
                fail_first = spec.get("fail_first", False)
                with owner.lock:
                    path_count = sum(1 for p, _r in owner.requests if p == self.path)
                if fail_first and path_count > 1:
                    status = 200
                ctype = spec.get("ctype", "video/mp2t")
                cl_override = spec.get("cl")
                gate = spec.get("gate")
                entered = spec.get("entered")
                self.close_connection = True
                rng = self.headers.get("Range")
                if rng and spec.get("support_range", True):
                    left, right = rng.replace("bytes=", "", 1).split("-", 1)
                    start = int(left) if left else 0
                    end = min(int(right) if right else len(body) - 1, len(body) - 1)
                    if start >= len(body):
                        status = 416
                        payload = b""
                        extra = {"Content-Range": "bytes */%d" % len(body)}
                    else:
                        status = 206
                        payload = body[start:end + 1]
                        extra = {
                            "Content-Range": "bytes %d-%d/%d" % (start, end, len(body)),
                        }
                else:
                    payload = body
                    extra = {}
                self.send_response(status)
                self.send_header("Content-Type", ctype)
                if "Content-Length" not in (cl_override or {}):
                    self.send_header("Content-Length", str(cl_override if cl_override is not None else len(payload)))
                for k, v in extra.items():
                    self.send_header(k, v)
                self.end_headers()
                try:
                    if entered is not None:
                        entered.set()
                    if gate is not None:
                        gate.wait(timeout=8)
                    if cl_override is not None and isinstance(cl_override, dict):
                        pass
                    if payload:
                        self.wfile.write(payload)
                        self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass

            def log_message(self, *_args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base_url = "http://127.0.0.1:%d" % self.server.server_port

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class _Relay:
    def __init__(self):
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), proxy.Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.port = self.server.server_port

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)

    def fetch(self, target, range_value=None, timeout=10):
        url = "/api/relay?u=" + urllib.parse.quote(target, safe="")
        headers = {"Range": range_value} if range_value else {}
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            conn.request("GET", url, headers=headers)
            resp = conn.getresponse()
            body = resp.read()
            return resp.status, dict(resp.getheaders()), body
        finally:
            conn.close()


class _SingleFlightBase(unittest.TestCase):
    def setUp(self):
        self.old_blocked = proxy._blocked_internal_url
        proxy._blocked_internal_url = lambda _url: False
        with proxy._relay_lock:
            self.old_cache = proxy.RELAY_CACHE.copy()
            self.old_stats = dict(proxy._relay_stats)
            proxy.RELAY_CACHE.clear()
            for key in proxy._relay_stats:
                proxy._relay_stats[key] = 0
        with proxy._relay_cond:
            self.old_inflight = dict(proxy._segment_download_inflight)
            proxy._segment_download_inflight.clear()
        with proxy._prefetch_lock:
            self.old_pf_inflight = proxy._prefetch_inflight.copy()
            self.old_pf_bytes = proxy._prefetch_uncached_bytes
            self.old_pf_host = dict(proxy._prefetch_host_inflight)
            proxy._prefetch_inflight.clear()
            proxy._prefetch_uncached_bytes = 0
            proxy._prefetch_host_inflight.clear()
        with proxy._MANIFEST_LOCK:
            self.old_manifests = proxy.MANIFEST_SEGS.copy()
            self.old_active_sets = {k: set(v) for k, v in proxy._active_manifest_sets.items()}
            self.old_active_snapshot = proxy._active_cache_keys_snapshot
            proxy.MANIFEST_SEGS.clear()
            proxy._active_manifest_sets.clear()
            proxy._active_cache_keys_snapshot = frozenset()
        with proxy._prefetch_lock:
            self.old_cancel_events = dict(proxy._prefetch_cancel_events)
            proxy._prefetch_cancel_events.clear()
        with proxy._stream_lock:
            self.old_stream_cache = proxy.STREAM_CACHE.copy()
        with proxy._hls_window_lock:
            self.old_hints = dict(proxy._hls_window_hints)
        self.old_pool = proxy._prefetch_pool
        self.relay = _Relay()
        self.origins = []

    def tearDown(self):
        proxy._prefetch_pool = self.old_pool
        for origin in self.origins:
            for spec in origin.routes.values():
                gate = spec.get("gate")
                if gate is not None:
                    gate.set()
            origin.close()
        self.relay.close()
        proxy._blocked_internal_url = self.old_blocked
        with proxy._relay_lock:
            proxy.RELAY_CACHE.clear()
            proxy.RELAY_CACHE.update(self.old_cache)
            proxy._relay_stats.clear()
            proxy._relay_stats.update(self.old_stats)
        with proxy._relay_cond:
            proxy._segment_download_inflight.clear()
            proxy._segment_download_inflight.update(self.old_inflight)
            proxy._relay_cond.notify_all()
        with proxy._prefetch_lock:
            proxy._prefetch_inflight.clear()
            proxy._prefetch_inflight.update(self.old_pf_inflight)
            proxy._prefetch_uncached_bytes = self.old_pf_bytes
            proxy._prefetch_host_inflight.clear()
            proxy._prefetch_host_inflight.update(self.old_pf_host)
            proxy._prefetch_cond.notify_all()
        with proxy._MANIFEST_LOCK:
            proxy.MANIFEST_SEGS.clear()
            proxy.MANIFEST_SEGS.update(self.old_manifests)
            proxy._active_manifest_sets.clear()
            proxy._active_manifest_sets.update(self.old_active_sets)
            proxy._active_cache_keys_snapshot = self.old_active_snapshot
        with proxy._prefetch_lock:
            proxy._prefetch_cancel_events.clear()
            proxy._prefetch_cancel_events.update(self.old_cancel_events)
        with proxy._stream_lock:
            proxy.STREAM_CACHE.clear()
            proxy.STREAM_CACHE.update(self.old_stream_cache)
        with proxy._hls_window_lock:
            proxy._hls_window_hints.clear()
            proxy._hls_window_hints.update(self.old_hints)

    def _origin(self, routes):
        origin = _Origin(routes)
        self.origins.append(origin)
        return origin


class SegmentSingleFlightTests(_SingleFlightBase):
    def test_non_range_client_shares_inflight_prefetch_without_second_upstream_request(self):
        gate = threading.Event()
        entered = threading.Event()
        body = b"S" * 64_000
        origin = self._origin({
            "/live/a.ts": {"body": body, "gate": gate, "entered": entered},
        })
        url = origin.base_url + "/live/a.ts"
        proxy._prefetch_segments([url], "none")
        self.assertTrue(entered.wait(2), "prefetch should open the origin request")

        result = {}

        def client():
            result["value"] = self.relay.fetch(url)

        thread = threading.Thread(target=client, daemon=True)
        thread.start()
        deadline = time.monotonic() + 1.0
        while time.monotonic() < deadline:
            if proxy._relay_stats["inflight_shared_hits"] >= 1:
                break
            time.sleep(0.01)
        self.assertEqual(proxy._relay_stats["inflight_shared_hits"], 1)
        self.assertEqual(origin.segment_requests, 1, "prefetch is still the only origin download")

        gate.set()
        thread.join(timeout=4)
        self.assertFalse(thread.is_alive())
        status, headers, received = result["value"]
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("Content-Length"), str(len(body)))
        self.assertEqual(received, body)
        self.assertEqual(origin.segment_requests, 1)
        self.assertEqual(proxy._relay_stats["upstream_segment_requests"], 1)
        self.assertGreaterEqual(proxy._relay_stats["cache_hits"], 1)
        self.assertNotIn(proxy._relay_cache_key(url), proxy._segment_download_inflight)

    def test_non_range_client_falls_back_to_stream_when_prefetch_fails(self):
        gate = threading.Event()
        entered = threading.Event()
        body = b"F" * 32_000
        origin = self._origin({
            "/live/fail.ts": {
                "body": body, "status": 403, "fail_first": True,
                "gate": gate, "entered": entered,
            },
        })
        url = origin.base_url + "/live/fail.ts"
        proxy._prefetch_segments([url], "none")
        self.assertTrue(entered.wait(2))
        result = {}
        thread = threading.Thread(
            target=lambda: result.setdefault("r", self.relay.fetch(url)), daemon=True)
        thread.start()
        deadline = time.monotonic() + 1
        while proxy._relay_stats["inflight_shared_hits"] < 1 and time.monotonic() < deadline:
            time.sleep(0.01)
        gate.set()
        thread.join(timeout=4)
        self.assertFalse(thread.is_alive())
        status, _headers, got = result["r"]
        self.assertEqual(status, 200)
        self.assertEqual(got, body)
        self.assertNotIn(proxy._relay_cache_key(url), proxy._segment_download_inflight)

    def test_non_range_client_wait_timeout_falls_back_to_stream(self):
        body = b"T" * 20_000
        origin = self._origin({"/live/slow.ts": {"body": body}})
        url = origin.base_url + "/live/slow.ts"
        cache_key = proxy._relay_cache_key(url)
        with proxy._relay_cond:
            proxy._segment_download_inflight[cache_key] = {
                "kind": "prefetch", "ts": time.monotonic(),
            }
        try:
            with mock.patch.object(proxy, "RELAY_SHARED_WAIT_TIMEOUT", 0.15):
                status, _headers, got = self.relay.fetch(url)
            self.assertEqual(status, 200)
            self.assertEqual(got, body)
        finally:
            with proxy._relay_cond:
                proxy._segment_download_inflight.pop(cache_key, None)
                proxy._relay_cond.notify_all()

    def test_stream_owner_stays_streaming_while_second_client_shares_cache(self):
        # First request must start yielding bytes immediately; second non-range client
        # waits on the in-flight stream owner and gets the completed body from cache
        # without issuing a second upstream request.
        total = 300 * 1024
        body = bytes(i % 251 for i in range(total))
        gate = threading.Event()
        entered = threading.Event()
        requests = []

        owner = self

        class ChunkedOrigin(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.close_connection = True
                requests.append(self.path)
                self.send_response(200)
                self.send_header("Content-Type", "video/mp2t")
                self.send_header("Content-Length", str(total))
                self.end_headers()
                try:
                    self.wfile.write(body[:128 * 1024])
                    self.wfile.flush()
                    entered.set()
                    gate.wait(timeout=5)
                    self.wfile.write(body[128 * 1024:])
                    self.wfile.flush()
                except OSError:
                    pass

            def log_message(self, *_args):
                pass

        origin_server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ChunkedOrigin)
        origin_server.daemon_threads = True
        t = threading.Thread(target=origin_server.serve_forever, daemon=True)
        t.start()
        self.addCleanup(origin_server.server_close)
        self.addCleanup(origin_server.shutdown)
        url = "http://127.0.0.1:%d/live/tail.ts" % origin_server.server_port

        first_result = {}

        def first_client():
            first_result["r"] = self.relay.fetch(url)

        t1 = threading.Thread(target=first_client, daemon=True)
        t1.start()
        self.assertTrue(entered.wait(2))
        self.assertFalse(gate.is_set(), "first client's stream is still open before tail")
        deadline = time.monotonic() + 1
        while (proxy._relay_cache_key(url) not in proxy._segment_download_inflight
               and time.monotonic() < deadline):
            time.sleep(0.01)

        second_result = {}

        def second_client():
            second_result["r"] = self.relay.fetch(url)

        t2 = threading.Thread(target=second_client, daemon=True)
        t2.start()
        deadline = time.monotonic() + 1
        while proxy._relay_stats["inflight_shared_hits"] < 1 and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(requests.count("/live/tail.ts"), 1)

        gate.set()
        t1.join(timeout=3)
        t2.join(timeout=3)
        self.assertFalse(t1.is_alive())
        self.assertFalse(t2.is_alive())
        self.assertEqual(first_result["r"][0], 200)
        self.assertEqual(first_result["r"][2], body)
        self.assertEqual(second_result["r"][0], 200)
        self.assertEqual(second_result["r"][2], body)
        self.assertEqual(requests.count("/live/tail.ts"), 1)
        self.assertIn(proxy._relay_cache_key(url), proxy.RELAY_CACHE)

    def test_range_request_does_not_wait_for_inflight_prefetch(self):
        body = bytes(range(256)) * 100
        origin = self._origin({"/live/range.ts": {"body": body}})
        url = origin.base_url + "/live/range.ts"
        cache_key = proxy._relay_cache_key(url)
        with proxy._relay_cond:
            proxy._segment_download_inflight[cache_key] = {
                "kind": "prefetch", "ts": time.monotonic(),
            }
        try:
            started = time.monotonic()
            status, headers, got = self.relay.fetch(url, range_value="bytes=10-99")
            elapsed = time.monotonic() - started
            self.assertLess(elapsed, 1.5)
            self.assertEqual(status, 206)
            self.assertEqual(got, body[10:100])
            self.assertEqual(headers["Content-Range"], "bytes 10-99/%d" % len(body))
        finally:
            with proxy._relay_cond:
                proxy._segment_download_inflight.pop(cache_key, None)
                proxy._relay_cond.notify_all()

    def test_prefetch_after_is_not_called_under_relay_lock(self):
        origin = self._origin({"/live/p.ts": {"body": b"P" * 1000}})
        url = origin.base_url + "/live/p.ts"
        seen = []

        def check_lock(_u, _ref):
            # Non-reentrant Lock.acquire(blocking=False) fails if already held by us.
            acquired = proxy._relay_lock.acquire(blocking=False)
            if acquired:
                proxy._relay_lock.release()
                seen.append("outside_lock")
            else:
                seen.append("inside_lock")

        proxy.RELAY_CACHE[proxy._relay_cache_key(url)] = (
            time.time(), 200, "video/mp2t", b"P" * 1000, False,
        )
        with mock.patch.object(proxy, "_prefetch_after", side_effect=check_lock):
            status, _h, body = self.relay.fetch(url)
        self.assertEqual(status, 200)
        self.assertEqual(len(body), 1000)
        self.assertEqual(seen, ["outside_lock"])


class PrefetchGovernanceTests(_SingleFlightBase):
    def test_prefetch_constants_support_multi_connection_throughput(self):
        self.assertEqual(proxy.PREFETCH_AHEAD, 8)
        self.assertEqual(proxy.PREFETCH_POOL_WORKERS, 8)
        self.assertEqual(proxy.PREFETCH_MAX_PER_HOST, 6)
        self.assertEqual(proxy.PREFETCH_MAX_INFLIGHT_TASKS, 12)
        self.assertEqual(proxy.PREFETCH_MAX_UNCACHED_BYTES, 32 * 1024 * 1024)
        self.assertFalse(hasattr(proxy, "PREFETCH_EST_SEGMENT_BYTES"))

    def test_inflight_task_and_host_limits_cap_prefetch_submissions(self):
        submitted = []

        class FakePool:
            def submit(self, fn):
                submitted.append(fn)

        pool = FakePool()
        urls = ["https://cdn-one.example/s%d.ts" % i for i in range(10)]
        urls += ["https://cdn-two.example/s%d.ts" % i for i in range(10)]
        with mock.patch.object(proxy, "_prefetch_pool", pool):
            proxy._prefetch_segments(urls, "none")

        # Host 1 reserves 6, host 2 fills remaining 6 of the 12 global in-flight slots.
        self.assertEqual(len(submitted), proxy.PREFETCH_MAX_INFLIGHT_TASKS)
        self.assertEqual(
            proxy._prefetch_host_inflight.get("cdn-one.example", 0), 6)
        self.assertEqual(
            proxy._prefetch_host_inflight.get("cdn-two.example", 0), 6)
        self.assertEqual(len(proxy._prefetch_inflight), proxy.PREFETCH_MAX_INFLIGHT_TASKS)
        # Submission gate counts tasks, not pre-estimated bytes.
        self.assertEqual(proxy._prefetch_uncached_bytes, 0)
        # Re-submitting same URLs while in-flight is deduplicated.
        with mock.patch.object(proxy, "_prefetch_pool", pool):
            proxy._prefetch_segments(urls, "none")
        self.assertEqual(len(submitted), len(proxy._prefetch_inflight))

    def test_uncached_byte_budget_counts_real_downloaded_bytes_and_releases(self):
        class InlinePool:
            def submit(self, fn):
                fn()

        seen_bytes = []

        def fake_relay(url, ref=None, max_bytes=None, cancel_event=None):
            proxy._prefetch_budget_add(5 * 1024 * 1024)
            proxy._prefetch_budget_add(5 * 1024 * 1024)
            with proxy._prefetch_lock:
                seen_bytes.append(proxy._prefetch_uncached_bytes)
            return 200, "video/mp2t", b"x" * 1024, None, False

        with mock.patch.object(proxy, "_prefetch_pool", InlinePool()), \
                mock.patch.object(proxy, "relay_url", side_effect=fake_relay):
            proxy._prefetch_segments(["https://cdn.example/real.ts"], "none")
        self.assertEqual(seen_bytes, [10 * 1024 * 1024])
        self.assertEqual(proxy._prefetch_uncached_bytes, 0)
        self.assertEqual(proxy._prefetch_inflight, set())
        self.assertEqual(proxy._prefetch_cancel_events, {})
        self.assertIn(proxy._relay_cache_key("https://cdn.example/real.ts"), proxy.RELAY_CACHE)

    def test_slow_prefetch_timeout_cancels_prefetch_and_foreground_streams(self):
        body = b"F" * 32_000
        origin = self._origin({"/live/slow-pf.ts": {"body": body}})
        url = origin.base_url + "/live/slow-pf.ts"
        cache_key = proxy._relay_cache_key(url)
        cancel_event = threading.Event()
        with proxy._prefetch_lock:
            proxy._prefetch_cancel_events[cache_key] = cancel_event
        with proxy._relay_cond:
            proxy._segment_download_inflight[cache_key] = {
                "kind": "prefetch", "ts": time.monotonic(),
            }
        try:
            with mock.patch.object(proxy, "RELAY_SHARED_WAIT_TIMEOUT", 0.1):
                status, _headers, got = self.relay.fetch(url)
            self.assertEqual(status, 200)
            self.assertEqual(got, body)
            self.assertTrue(cancel_event.is_set(), "foreground takeover must cancel slow prefetch")
            self.assertNotIn(cache_key, proxy._segment_download_inflight)
        finally:
            with proxy._prefetch_lock:
                proxy._prefetch_cancel_events.pop(cache_key, None)
            with proxy._relay_cond:
                proxy._segment_download_inflight.pop(cache_key, None)
                proxy._relay_cond.notify_all()

    def test_cancelled_prefetch_stops_body_read_and_skips_referer_retry_and_cache(self):
        class CancelResp:
            status = 200
            headers = {"Content-Type": "video/mp2t"}

            def __init__(self, event):
                self.event = event
                self.reads = 0
                self.closed = False

            def read(self, n=-1):
                self.reads += 1
                self.event.set()
                return b"A" * min(n, 65536)

            def close(self):
                self.closed = True

        url = "https://source.example/live/cancel.ts"
        event = threading.Event()
        resp = CancelResp(event)
        with mock.patch.object(proxy, "HAS_URLLIB3", False), \
                mock.patch.object(proxy, "_open_upstream", return_value=(resp, url)) as opener:
            status, _ct, _body, _err, _m = proxy.relay_url(
                url, "ref", max_bytes=8 * 1024 * 1024, cancel_event=event)
        self.assertEqual(status, 502)
        self.assertEqual(opener.call_count, 1, "cancel must not retry other Referer strategies")
        self.assertEqual(resp.reads, 1, "cancel must stop chunk loop before reading more")
        self.assertTrue(resp.closed)
        self.assertNotIn(proxy._relay_cache_key(url), proxy.RELAY_CACHE)

    def test_trim_relay_protects_active_manifest_segments_before_non_active(self):
        now = time.time()
        active_url = "https://cdn.example/active-old.ts"
        inactive_urls = ["https://cdn.example/inactive-%d.ts" % i for i in range(20)]
        active_key = proxy._relay_cache_key(active_url)
        for index, url in enumerate(inactive_urls):
            proxy.RELAY_CACHE[proxy._relay_cache_key(url)] = (
                now - 100 + index, 200, "video/mp2t", b"A" * 64, False)
        # Active segment is the OLDEST timestamp, so plain LRU would evict it first.
        proxy.RELAY_CACHE[active_key] = (now - 999, 200, "video/mp2t", b"B" * 64, False)
        with mock.patch.object(proxy, "RELAY_CACHE_MAX", 12), \
                mock.patch.object(proxy, "_prefetch_segments"):
            proxy._remember_manifest("https://cdn.example/child.m3u8", [active_url], "none")
            with proxy._relay_lock:
                proxy._trim_relay()
        self.assertIn(active_key, proxy.RELAY_CACHE)
        self.assertLessEqual(len(proxy.RELAY_CACHE), 12)

    def test_active_manifest_snapshot_keeps_only_two_most_recent_manifests(self):
        manifests = [
            ("https://cdn.example/m%d.m3u8" % i,
             ["https://cdn.example/m%d-%d.ts" % (i, j) for j in range(4)])
            for i in range(3)
        ]
        with mock.patch.object(proxy, "_prefetch_segments"):
            for url, segs in manifests:
                proxy._remember_manifest(url, segs, "none")
        with proxy._MANIFEST_LOCK:
            self.assertEqual(len(proxy._active_manifest_sets), 2)
        first_key = proxy._relay_cache_key(manifests[0][0])
        second_seg = proxy._relay_cache_key(manifests[1][1][0])
        third_seg = proxy._relay_cache_key(manifests[2][1][0])
        self.assertNotIn(first_key, proxy._active_cache_keys_snapshot)
        self.assertNotIn(proxy._relay_cache_key(manifests[0][1][0]), proxy._active_cache_keys_snapshot)
        self.assertIn(second_seg, proxy._active_cache_keys_snapshot)
        self.assertIn(third_seg, proxy._active_cache_keys_snapshot)

    def test_prefetch_cleans_budget_and_inflight_on_relay_url_exception(self):
        class InlinePool:
            def submit(self, fn):
                fn()

        with mock.patch.object(proxy, "_prefetch_pool", InlinePool()), \
                mock.patch.object(proxy, "relay_url", side_effect=RuntimeError("boom")):
            proxy._prefetch_segments(["https://cdn.example/a.ts"], "none")
        self.assertEqual(proxy._prefetch_inflight, set())
        self.assertEqual(proxy._prefetch_uncached_bytes, 0)
        self.assertEqual(proxy._prefetch_host_inflight, {})
        self.assertEqual(proxy._segment_download_inflight, {})

    def test_prefetch_skips_segment_already_downloaded_by_foreground_stream(self):
        cache_key = proxy._relay_cache_key("https://cdn.example/in-stream.ts")
        with proxy._relay_cond:
            proxy._segment_download_inflight[cache_key] = {
                "kind": "stream", "ts": time.monotonic(),
            }
        try:
            with mock.patch.object(proxy, "relay_url") as mocked_url:
                proxy._prefetch_segments(
                    ["https://cdn.example/in-stream.ts"], "none")
            mocked_url.assert_not_called()
            self.assertEqual(proxy._prefetch_inflight, set())
            self.assertEqual(proxy._prefetch_uncached_bytes, 0)
            # Foreground stream ownership is untouched.
            self.assertEqual(
                proxy._segment_download_inflight[cache_key]["kind"], "stream")
        finally:
            with proxy._relay_cond:
                proxy._segment_download_inflight.clear()
                proxy._relay_cond.notify_all()

    def test_relay_url_size_guard_rejects_large_content_length(self):
        url = "https://source.example/live/big.ts"

        class FakeResp:
            def __init__(self):
                self.status = 200
                self.headers = {
                    "Content-Type": "video/mp2t",
                    "Content-Length": str(20 * 1024 * 1024),
                }
                self.data = b"x" * 1024
                self.closed = False
                self.released = False

            def read(self, n=-1):
                return self.data

            def read1(self, n=-1):
                return self.data[:n]

            def close(self):
                self.closed = True

            def release_conn(self):
                self.released = True

        for use_urllib3 in (True, False):
            with self.subTest(urllib3=use_urllib3):
                resp = FakeResp()
                with mock.patch.object(proxy, "HAS_URLLIB3", use_urllib3), \
                        mock.patch.object(proxy, "_open_upstream", return_value=(resp, url)):
                    with mock.patch.object(
                        proxy, "_release_relay_response", wraps=proxy._release_relay_response
                    ) as release:
                        status, _ct, _body, err, _m = proxy.relay_url(
                            url, max_bytes=8 * 1024 * 1024)
                self.assertEqual(status, 502)
                self.assertIsNotNone(err)
                self.assertNotIn(proxy._relay_cache_key(url), proxy.RELAY_CACHE)
                # Unread oversized bodies must not be returned to a keep-alive pool.
                self.assertTrue(all(call.kwargs.get("fully_read") is False
                                    for call in release.call_args_list))
                if use_urllib3:
                    self.assertTrue(resp.released)
                else:
                    self.assertTrue(resp.closed)

    def test_prefetch_rejects_streaming_body_over_limit_without_cache(self):
        # Stream with unknown Content-Length via Transfer-Encoding: chunked, >8MB.
        chunk = b"A" * (512 * 1024)

        class ChunkedResp:
            status = 200
            headers = {"Content-Type": "video/mp2t", "Transfer-Encoding": "chunked"}

            def __init__(self):
                self.sent = 0
                self.closed = False

            def read1(self, size):
                self.sent += 1
                if self.sent > 40:
                    return b""
                return chunk[:size]

            def read(self, size):
                return self.read1(size)

            def close(self):
                self.closed = True

        instances = []

        def open_resp(*_args, **_kwargs):
            inst = ChunkedResp()
            instances.append(inst)
            return inst, url

        url = "https://source.example/live/huge.ts"
        with mock.patch.object(proxy, "HAS_URLLIB3", False), \
                mock.patch.object(proxy, "_open_upstream", side_effect=open_resp):
            status, _ct, _body, _err, _m = proxy.relay_url(
                url, "none", max_bytes=8 * 1024 * 1024)
        self.assertEqual(status, 502)
        self.assertTrue(instances)
        for resp in instances:
            self.assertTrue(resp.closed)
            self.assertLessEqual(resp.sent, 34)
        self.assertNotIn(proxy._relay_cache_key(url), proxy.RELAY_CACHE)


class HlsWindowHintTests(_SingleFlightBase):
    def test_real_local_http_probe_populates_hints_and_resolve_payload(self):
        playlist = (
            b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n"
            b"#EXTINF:2.5,\nseg-1.ts\n"
            b"#EXTINF:4.0,\nseg-2.ts\n"
            b"#EXTINF:3.5,\nseg-3.ts\n"
        )
        origin = self._origin({
            "/live/index.m3u8": {
                "body": playlist,
                "ctype": "application/vnd.apple.mpegurl",
            },
            "/live/seg-3.ts": {"body": b"S" * 1024},
            "/live/seg-2.ts": {"body": b"S" * 1024},
        })
        stream_url = origin.base_url + "/live/index.m3u8"
        embed_referer = "https://example-referer.test/embed"

        # Verify probe directly (real HTTP, unmocked probe function).
        self.assertTrue(proxy._probe_88z_hls_playable(stream_url, embed_referer))
        hint = proxy._get_hls_window_hint(stream_url, embed_referer)
        self.assertIsNotNone(hint)
        self.assertEqual(hint["window_ms"], 10000)
        self.assertEqual(hint["segment_ms"], 4000)

        # Clear hints then run resolve_88zhibo_stream with real _probe_88z_hls_playable.
        with proxy._hls_window_lock:
            proxy._hls_window_hints.clear()
        source_links = [{"name": "线路A2", "url": stream_url}]
        with mock.patch.object(
            proxy, "_resolve_88zhibo_link", return_value=(stream_url, embed_referer, "线路A2")
        ), mock.patch.object(
            proxy, "_probe_88z_hls_playable", wraps=proxy._probe_88z_hls_playable
        ) as real_probe:
            payload, cached = proxy.resolve_88zhibo_stream(
                "990001", "a2", fresh=True, source_links=source_links)
        self.assertFalse(cached)
        self.assertIsNone(payload["error"])
        self.assertEqual(payload["window_ms"], 10000)
        self.assertEqual(payload["segment_ms"], 4000)
        real_probe.assert_called_once_with(stream_url, embed_referer)

        # STREAM_CACHE hit also carries the hint fields without re-probing.
        cached_payload, cached_flag = proxy.resolve_88zhibo_stream(
            "990001", "a2", fresh=False, source_links=source_links)
        self.assertTrue(cached_flag)
        self.assertEqual(cached_payload["window_ms"], 10000)
        self.assertEqual(cached_payload["segment_ms"], 4000)
        real_probe.assert_called_once()

    def test_stale_or_unknown_hint_is_not_attached_to_payload(self):
        stream_url = "https://cdn.example.test/live.m3u8"
        embed_referer = "https://referer.example.test/"
        source_links = [{"name": "线路A2", "url": stream_url}]
        with mock.patch.object(
            proxy, "_resolve_88zhibo_link", return_value=(stream_url, embed_referer, "线路A2")
        ), mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            payload, _ = proxy.resolve_88zhibo_stream(
                "990002", "a2", fresh=True, source_links=source_links)
            self.assertNotIn("window_ms", payload)
            self.assertNotIn("segment_ms", payload)

            proxy._store_hls_window_hint(stream_url, embed_referer, [4.0, 4.0])
            with proxy._hls_window_lock:
                for entry in proxy._hls_window_hints.values():
                    entry["ts"] -= proxy._HLS_WINDOW_HINT_TTL + 1
            proxy.STREAM_CACHE.clear()
            expired_payload, _ = proxy.resolve_88zhibo_stream(
                "990002", "a2", fresh=True, source_links=source_links)
            self.assertNotIn("window_ms", expired_payload)
            self.assertNotIn("segment_ms", expired_payload)

    def test_hint_cache_capacity_stays_bounded(self):
        for i in range(proxy._HLS_WINDOW_HINT_MAX + 50):
            proxy._store_hls_window_hint("https://cdn.example/%d.m3u8" % i, "r", [2.0])
        self.assertLessEqual(len(proxy._hls_window_hints), proxy._HLS_WINDOW_HINT_MAX)


if __name__ == "__main__":
    unittest.main()
