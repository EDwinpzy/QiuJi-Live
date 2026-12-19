"""88zhibo football source parsing and stream resolution contracts.

All network access is replaced with local fixtures. Stream URLs use the reserved
``example`` domain and contain no signed query parameters or upstream tokens.
"""
import base64
import binascii
import json
import pathlib
import sys
import threading
import time
import unittest
import urllib.parse
import urllib.request
from datetime import datetime
from http.server import ThreadingHTTPServer
from unittest import mock


BACKEND = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

import proxy  # noqa: E402


def _source_response(links, match_id=None, share_link=None):
    """Build the static prefix/suffix wrapper used by the source endpoint."""
    payload = {"links": links}
    if share_link is not None:
        payload["shareLink"] = share_link
    elif match_id is not None:
        payload["shareLink"] = "/live/%s/source" % match_id
    packed = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    encoded = base64.b64encode(packed).decode("ascii").rstrip("=")
    return json.dumps({"data": "MJZaFd" + encoded + "xy"})


def _source_id(item):
    """Return one source item's contract ID and fail loudly for invalid fixtures."""
    source_id = proxy._88z_source_id(item)
    if not source_id:
        raise AssertionError("source fixture has no stable ID: %r" % (item,))
    return source_id


def _source_ids(links):
    return [_source_id(item) for item in links]


def _legacy_source_id(index, width=1):
    """Build an obsolete positional ID only for rejection contract tests."""
    return "88z_%0*d" % (width, index)


class ZhiBo88LiveTest(unittest.TestCase):
    def test_philippine_ncaa_basketball_is_not_a_live_football_sample(self):
        page = '''<li class="live-list-group-time">2026-10-26</li>
        <li class="group-game-item" data-id="130212">
          <span class="game-type">菲NCAA</span>
          <span class="team-name">CSB开拓者</span>
          <span class="team-name">玛布亚红雀</span>
          <span class="category-game-time">15:00</span>
          <a href="/live/130212/play">直播中</a>
        </li>'''
        self.assertEqual([], proxy.parse_matches(page))

    def test_legacy_football_vpn_query_does_not_select_a_proxy_route(self):
        handler = object.__new__(proxy.Handler)
        observed = []
        with mock.patch.object(proxy.Handler, "_do_get", side_effect=observed.append):
            for path in ("/api/matches?fresh=1&football_vpn=1", "/api/matches?fresh=1"):
                handler.path = path
                handler.do_GET()
        self.assertEqual(["/api/matches", "/api/matches"], [item.path for item in observed])
        self.assertFalse(hasattr(proxy, "FOOTBALL_PROXY_URL"))
        self.assertFalse(hasattr(proxy, "_UPSTREAM_PROXY_URL"))

    def test_schedule_fetch_uses_explicit_direct_opener(self):
        response = mock.MagicMock()
        response.__enter__.return_value.read.return_value = "足球赛程".encode("utf-8")
        with mock.patch.object(proxy._direct_opener, "open", return_value=response) as direct, \
                mock.patch.object(proxy.urlreq, "urlopen") as implicit:
            self.assertEqual("足球赛程", proxy.fetch_source())
            direct.assert_called_once()
            implicit.assert_not_called()

    def test_schedule_fetch_rotates_to_backup_mirror(self):
        primary = "https://primary.example/"
        backup = "https://backup.example/"
        response = mock.MagicMock()
        response.__enter__.return_value.read.return_value = "足球赛程".encode("utf-8")
        with mock.patch.object(proxy, "SOURCE_MIRRORS", [primary, backup]), \
                mock.patch.dict(proxy._active_source, {"i": 0, "url": primary}, clear=True), \
                mock.patch.object(
                    proxy._direct_opener, "open",
                    side_effect=[OSError("dns"), response],
                ) as opened:
            self.assertEqual("足球赛程", proxy.fetch_source())
            self.assertEqual(1, proxy._active_source["i"])
            self.assertEqual(backup, proxy._active_source["url"])
            self.assertEqual(
                [primary, backup],
                [call.args[0].full_url for call in opened.call_args_list],
            )

    def test_source_endpoint_uses_active_mirror_and_rotates_on_failure(self):
        primary = "https://primary.example/"
        backup = "https://backup.example/"
        links = [{"name": "线路A2", "url": "https://media.example/live/a2.m3u8"}]
        calls = []

        def fake_fetch(url, **kwargs):
            calls.append((url, kwargs.get("referer")))
            if url.startswith(primary):
                raise OSError("dns")
            return _source_response(links, match_id="880900")

        with mock.patch.object(proxy, "SOURCE_MIRRORS", [primary, backup]), \
                mock.patch.dict(proxy._active_source, {"i": 0, "url": primary}, clear=True), \
                mock.patch.object(proxy, "fetch_url", side_effect=fake_fetch):
            actual = proxy._88z_source_links("880900", fresh=True)
            self.assertEqual(links, actual)
            self.assertEqual(
                [
                    (primary + "live/880900/source", primary),
                    (backup + "live/880900/source", backup),
                ],
                calls,
            )
            self.assertEqual(1, proxy._active_source["i"])
            self.assertEqual(backup, proxy._active_source["url"])

    def test_parse_filters_non_football_keeps_four_routes_in_order_with_nested_li(self):
        page = """
        <li class="live-list-group-time">2026-10-11</li>
        <li class="group-game-item" data-id="880101">
          <span class="game-type">NBA</span>
          <span class="team-name">篮球主队</span><span class="team-name">篮球客队</span>
          <span class="category-game-time">19:00</span>
          <a href="/live/880101/play">直播</a>
        </li>
        <li class="group-game-item" data-id="880102">
          <span class="game-type">英超</span>
          <ul><li class="home"><span class="team-name">主队</span></li></ul>
          <span class="team-name">客队</span>
          <span class="category-game-time">20:00</span>
          <a href="/live/880102/play">直播</a>
        </li>
        """

        with mock.patch.object(proxy, "_now_cn", return_value=datetime(2026, 10, 11, 19, 30)):
            matches = proxy.parse_matches(page)

        self.assertEqual(["880102"], [item["match_id"] for item in matches])
        self.assertEqual(
            ["a2", "migu", "q3", "c4"],
            [channel["src"] for channel in matches[0]["channels"]],
        )
        self.assertEqual(
            ["线路A2", "线路migu", "线路Q3", "线路C4"],
            [channel["name"] for channel in matches[0]["channels"]],
        )

    def test_duplicate_rows_collapse_and_generic_league_is_filled_from_7m(self):
        page = '''
        <li class="live-list-group-time">2026-11-08</li>
        <li class="group-game-item" data-id="128508">
          <span class="game-type">法甲联赛 第10轮</span>
          <span class="team-name">欧塞尔</span><span class="team-name">巴黎FC</span>
          <span class="category-game-time">00:15</span><a href="/live/128508/play">暂无</a>
        </li>
        <li class="group-game-item" data-id="130975">
          <span class="game-type">法甲</span>
          <span class="team-name">欧塞尔</span><span class="team-name">巴黎FC</span>
          <span class="category-game-time">02:00</span><a href="/live/130975/play">直播中</a>
        </li>
        <li class="group-game-item" data-id="129499">
          <span class="game-type">足球综合</span>
          <span class="team-name">诺丁汉森林</span><span class="team-name">曼城</span>
          <span class="category-game-time">01:30</span><a href="/live/129499/play">直播中</a>
        </li>
        <li class="group-game-item" data-id="128509">
          <span class="game-type">法甲联赛 第10轮</span>
          <span class="team-name">巴黎圣日耳曼</span><span class="team-name">特鲁瓦</span>
          <span class="category-game-time">03:45</span><a href="/live/128509/play">暂无</a>
        </li>
        <li class="group-game-item" data-id="130976">
          <span class="game-type">法甲联赛 第10轮</span>
          <span class="team-name">巴黎圣日耳曼</span><span class="team-name">特鲁瓦</span>
          <span class="category-game-time">04:05</span><a href="/live/130976/play">暂无</a>
        </li>
        '''
        score_table = {
            ("欧塞尔", "巴黎FC"): {
                "league": "法甲", "state": 1, "hs": "0", "as": "0",
                "start": "2026,11,08,02,00,0", "_id": "5073617",
            },
            ("诺丁汉森林", "曼城"): {
                "league": "英超", "state": 1, "hs": "2", "as": "0",
                "start": "2026,11,08,01,30,0", "_id": "5081882",
            },
            ("巴黎", "特鲁瓦"): {
                "league": "法甲", "state": 17, "hs": "0", "as": "0",
                "start": "2026,11,08,04,05,0", "_id": "5073621",
            },
        }

        with mock.patch.object(proxy, "_now_cn", return_value=datetime(2026, 11, 8, 2, 5)), \
                mock.patch.object(proxy, "_fetch_7m_scores", return_value=score_table):
            payload = proxy._build_matches_payload(proxy.parse_matches(page))

        by_teams = {(m["home"], m["away"]): m for m in payload["matches"]}
        self.assertEqual(3, payload["count"])
        self.assertEqual("130975", by_teams[("欧塞尔", "巴黎FC")]["match_id"])
        self.assertEqual("法甲", by_teams[("欧塞尔", "巴黎FC")]["league"])
        self.assertEqual("英超", by_teams[("诺丁汉森林", "曼城")]["league"])
        self.assertEqual("130976", by_teams[("巴黎圣日耳曼", "特鲁瓦")]["match_id"])
        self.assertIn("英超", [league["name"] for league in payload["leagues"]])

    def test_source_labels_keep_postponed_and_cancelled_matches_out_of_clock_projection(self):
        page = '''
        <li class="live-list-group-time">2026-10-11</li>
        <li class="group-game-item" data-id="880201">
          <span class="game-type">英超</span><span class="team-name">甲队</span><span class="team-name">乙队</span>
          <span class="category-game-time">20:00</span><a href="/live/880201/play">延期</a>
        </li>
        <li class="group-game-item" data-id="880202">
          <span class="game-type">英超</span><span class="team-name">丙队</span><span class="team-name">丁队</span>
          <span class="category-game-time">20:00</span><a href="/live/880202/play">待定</a>
        </li>
        <li class="group-game-item" data-id="880203">
          <span class="game-type">英超</span><span class="team-name">戊队</span><span class="team-name">己队</span>
          <span class="category-game-time">20:00</span><a href="/live/880203/play">已取消</a>
        </li>
        <li class="group-game-item" data-id="880204">
          <span class="game-type">英超</span><span class="team-name">庚队</span><span class="team-name">辛队</span>
          <span class="category-game-time">20:00</span><a href="/live/880204/play">直播中</a>
        </li>
        '''

        with mock.patch.object(proxy, "_now_cn", return_value=datetime(2026, 10, 11, 22, 30)):
            matches = proxy.parse_matches(page)

        by_id = {item["match_id"]: item for item in matches}
        self.assertEqual("postponed", by_id["880201"]["status"])
        self.assertEqual("pending", by_id["880202"]["status"])
        self.assertEqual("cancelled", by_id["880203"]["status"])
        self.assertEqual("finished", by_id["880204"]["status"])

    def test_7m_void_state_is_authoritative_and_mapped_to_a_visible_hold_status(self):
        match = {
            "home": "甲队", "away": "乙队", "date": "10-11", "date_full": "2026-10-11",
            "status": "live", "minute": "85",
        }
        state_table = {
            ("甲队", "乙队"): {"state": 13, "hs": "", "as": "", "start": "2026,10,11,20,0,0"},
        }
        with mock.patch.object(proxy, "_fetch_7m_scores", return_value=state_table):
            proxy.merge_7m_scores({"matches": [match]})

        self.assertEqual("postponed", match["status"])
        self.assertTrue(match["_status_authoritative"])

    def test_source_wrapper_decodes_and_rejects_malformed_data(self):
        links = [{"name": "线路A2", "url": "https://media.example/live/a2.m3u8"}]
        self.assertEqual(links, proxy._decode_88zhibo_source_links(_source_response(links)))

        with self.assertRaises(ValueError):
            proxy._decode_88zhibo_source_links(json.dumps({"data": ""}))
        with self.assertRaises((ValueError, binascii.Error)):
            proxy._decode_88zhibo_source_links(json.dumps({"data": "MJZaFd%%%xy"}))

    def test_direct_resolver_selects_dynamic_lines_and_keeps_embed_referer(self):
        embeds = {
            "a2": "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fa2.m3u8",
            "migu": "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fmigu12.m3u8",
            "q3": "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fq3.m3u8",
            "c4": "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fc4.m3u8",
        }
        links = [
            {"name": "线路A2", "url": embeds["a2"]},
            {"name": "线路migu", "url": embeds["migu"]},
            {"name": "线路Q3", "url": embeds["q3"]},
            {"name": "线路C4", "url": embeds["c4"]},
        ]
        calls = []

        def fake_fetch(url, **kwargs):
            calls.append((url, kwargs))
            return source_body

        expected = {
            _source_id(links[0]): (
                "https://media.example/live/a2.m3u8", embeds["a2"], "线路A2"),
            _source_id(links[1]): (
                "https://media.example/live/migu12.m3u8", embeds["migu"], "线路migu"),
            _source_id(links[2]): (
                "https://media.example/live/q3.m3u8", embeds["q3"], "线路Q3"),
            _source_id(links[3]): (
                "https://media.example/live/c4.m3u8", embeds["c4"], "线路C4"),
        }
        with mock.patch.object(proxy, "fetch_url", side_effect=fake_fetch):
            actual = {
                src: proxy._resolve_88zhibo_direct("880103", src, source_links=links)
                for src in expected
            }

        self.assertEqual(expected, actual)
        self.assertEqual(0, len(calls))  # source_links avoid refetching one list per line

    def test_generic_embed_parser_extracts_static_hls_from_external_script(self):
        page_url = "https://player.example/watch/fixture"
        script_url = "https://player.example/assets/player.js"

        def fake_fetch(url, referer, **kwargs):
            if url == page_url:
                return '<script src="/assets/player.js"></script>', page_url
            if url == script_url:
                return 'const file = "https://media.example/live/english.m3u8?token=fixture";', script_url
            raise AssertionError("unexpected URL: %s" % url)

        with mock.patch.object(proxy, "_88z_fetch_public_text", side_effect=fake_fetch):
            stream_url, embed_referer = proxy._88z_generic_embed_hls_url(page_url)

        self.assertEqual("https://media.example/live/english.m3u8?token=fixture", stream_url)
        self.assertEqual(page_url, embed_referer)

    def test_http_player_page_is_upgraded_and_keeps_https_referer(self):
        cleartext = "http://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fa2.m3u8"
        upgraded = "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fa2.m3u8"
        with mock.patch.object(proxy, "_88z_generic_embed_hls_url") as generic:
            stream_url, referer, label = proxy._resolve_88zhibo_link(
                {"name": "线路A2", "url": cleartext}, "线路A2", match_id="880108")

        self.assertEqual("https://media.example/live/a2.m3u8", stream_url)
        self.assertEqual(upgraded, referer)
        self.assertEqual("线路A2", label)
        generic.assert_not_called()

    def test_cleartext_player_page_is_never_fetched_after_https_upgrade(self):
        cleartext = "http://player.example/watch/fixture"
        upgraded = "https://player.example/watch/fixture"
        seen = []

        def fake_fetch(url, referer, **kwargs):
            seen.append((url, referer))
            if url != upgraded:
                raise ValueError("播放器页面不是受支持的公开 HTTPS 地址")
            return '<script>const file="https://media.example/live/a2.m3u8"</script>', upgraded

        with mock.patch.object(proxy, "_88z_fetch_public_text", side_effect=fake_fetch):
            stream_url, referer, _label = proxy._resolve_88zhibo_link(
                {"name": "线路A2", "url": cleartext}, "线路A2", match_id="880109")

        self.assertEqual("https://media.example/live/a2.m3u8", stream_url)
        self.assertEqual(upgraded, referer)
        self.assertEqual([(upgraded, proxy.SOURCE_URL)], seen)

    def test_nested_dynamic_player_url_is_followed_over_public_https(self):
        prefix = "https://player.example/paps.html?id="
        outer_url = "https://play.example/outer?id=1"
        nested_url = prefix + "opaque%2Fpayload"
        outer_page = (
            '<script>const playerUrlBase64="%s";const encodedStr="opaque%%2Fpayload";</script>'
            % base64.b64encode(prefix.encode("utf-8")).decode("ascii").rstrip("=")
        )
        seen = []

        def fake_fetch(url, referer, **kwargs):
            seen.append(url)
            if url == outer_url:
                return outer_page, outer_url
            if url == nested_url:
                return '<script>var originalUrl="https://media.example/live/domestic.m3u8"</script>', nested_url
            raise AssertionError("unexpected URL: %s" % url)

        with mock.patch.object(proxy, "_88z_fetch_public_text", side_effect=fake_fetch):
            stream_url, embed_referer = proxy._88z_generic_embed_hls_url(
                outer_url, match_id="880110")

        self.assertEqual("https://media.example/live/domestic.m3u8", stream_url)
        self.assertEqual(nested_url, embed_referer)
        self.assertEqual([outer_url, nested_url], seen)

    def test_nested_dynamic_player_url_rejects_cleartext_and_internal_targets(self):
        def page(prefix):
            return (
                '<script>const playerUrlBase64="%s";const encodedStr="opaque";</script>'
                % base64.b64encode(prefix.encode("utf-8")).decode("ascii").rstrip("=")
            )

        for prefix in (
            "http://player.example/paps.html?id=",
            "https://127.0.0.1/paps.html?id=",
            "https://user:secret@player.example/paps.html?id=",
            "https://player.example/paps.html?other=",
        ):
            with self.subTest(prefix=prefix):
                self.assertEqual([], proxy._88z_dynamic_player_urls(page(prefix)))

    def test_android_decrypt_bridge_receives_utf8_html_and_validates_result(self):
        page_url = "https://player.example/paps.html?id=opaque"
        page = '<script>var originalUrl="https://media.example/live/中文.m3u8"</script>'
        response = mock.MagicMock()
        response.__enter__.return_value.read.return_value = json.dumps(
            {"url": "https://media.example/live/domestic.m3u8"}).encode("utf-8")

        with mock.patch.object(proxy, "ANDROID_MODE", True), \
                mock.patch.object(proxy._direct_opener, "open", return_value=response) as opened:
            stream_url = proxy._88z_android_decrypt(page, page_url, "880111")

        self.assertEqual("https://media.example/live/domestic.m3u8", stream_url)
        request = opened.call_args.args[0]
        self.assertEqual(proxy.ANDROID_DECRYPT_URL, request.full_url)
        body = json.loads(request.data.decode("utf-8"))
        self.assertEqual(page, body["html"])
        self.assertEqual("880111", body["matchId"])
        self.assertEqual(page_url, body["baseUrl"])

        for bad_url in (None, "", "file:///data/local/tmp/stream.m3u8",
                        "http://127.0.0.1:8090/stream.m3u8"):
            with self.subTest(bad_url=bad_url):
                response.__enter__.return_value.read.return_value = json.dumps(
                    {"url": bad_url}).encode("utf-8")
                with mock.patch.object(proxy, "ANDROID_MODE", True), \
                        mock.patch.object(proxy._direct_opener, "open", return_value=response):
                    with self.assertRaisesRegex(ValueError, "未返回公开 HLS 地址"):
                        proxy._88z_android_decrypt(page, page_url, "880111")

    def test_android_decrypt_bridge_rejects_non_public_player_page(self):
        for page_url in (
            "http://player.example/paps.html?id=opaque",
            "https://127.0.0.1/paps.html?id=opaque",
            "https://user:secret@player.example/paps.html?id=opaque",
        ):
            with self.subTest(page_url=page_url):
                with mock.patch.object(proxy, "ANDROID_MODE", True), \
                        mock.patch.object(proxy._direct_opener, "open") as opened:
                    with self.assertRaisesRegex(ValueError, "解密页面"):
                        proxy._88z_android_decrypt("<html></html>", page_url, "880112")
                opened.assert_not_called()

    def test_android_decrypt_is_not_available_outside_the_device(self):
        with mock.patch.object(proxy, "ANDROID_MODE", False), \
                mock.patch.object(proxy._direct_opener, "open") as opened:
            with self.assertRaisesRegex(ValueError, "Android 解密桥不可用"):
                proxy._88z_android_decrypt(
                    "<html></html>", "https://player.example/paps.html?id=opaque", "880113")
        opened.assert_not_called()

    def test_src_all_returns_every_probed_hls_route_and_hides_dead_routes(self):
        match_id = "880107"
        links = [
            {"name": "线路Q3", "url": "https://media.example/live/q3.m3u8"},
            {"name": "English-USA (HD)", "url": "https://media.example/live/usa.m3u8"},
            {"name": "线路A2", "url": "https://media.example/live/a2.m3u8"},
            {"name": "线路C4", "url": "https://media.example/live/dead-c4.m3u8"},
            {"name": "线路A2", "url": "https://media.example/live/a2-alt.m3u8"},
        ]
        cache_keys = ["%s-%s" % (source_id, match_id) for source_id in _source_ids(links)]
        previous = {key: proxy.STREAM_CACHE.pop(key, None) for key in cache_keys}
        try:
            with mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                    mock.patch.object(proxy, "_probe_88z_hls_playable", side_effect=lambda url, _ref: "dead" not in url) as probe:
                payload, cached = proxy.resolve_88zhibo_streams(match_id, fresh=True)

            self.assertFalse(cached)
            self.assertEqual(
                ["线路A2", "线路A2 (2)", "线路Q3", "English-USA (HD)"],
                [source["name"] for source in payload["sources"]],
            )
            self.assertEqual(_source_id(links[2]), payload["source"])
            self.assertEqual("https://media.example/live/a2.m3u8", payload["url"])
            self.assertNotIn("dead", " ".join(source["url"] for source in payload["sources"]))
            self.assertEqual(len(links), probe.call_count)
        finally:
            for key in cache_keys:
                proxy.STREAM_CACHE.pop(key, None)
                if previous[key] is not None:
                    proxy.STREAM_CACHE[key] = previous[key]

    def test_independent_embed_routes_match_exact_labels_then_fail_closed_without_hls(self):
        page_url = "https://embed.st/embed/admin/ppv-example-match/1"
        loader_url = "https://capitalhospitals.org/1/opaque-local-fixture"
        page = '<script data-cfasync="false" src="%s"></script>' % loader_url
        labels = [
            "English-ESPN+ (HD)", "English-Paramount+ (HD)", "English-USA (HD)",
            "French-Ligue 1+ (HD)", "English-Sky Sports Premier League (HD)",
        ]
        for index, label in enumerate(labels):
            with self.subTest(label=label):
                links = [
                    {"name": label + " alternate", "url": "https://unrelated.example/alternate"},
                    {"name": label, "url": page_url},
                ]

                def fake_fetch(url, **kwargs):
                    if url == page_url:
                        return page
                    raise AssertionError("unexpected URL: %s" % url)

                with mock.patch.object(proxy, "fetch_url", side_effect=fake_fetch), \
                        mock.patch.object(
                            proxy, "_88z_fetch_embed_script",
                            side_effect=ValueError("embed 播放脚本请求失败 HTTP 403"),
                        ) as fetch_script:
                    with self.assertRaisesRegex(ValueError, "HTTP 403，无法静态解析 HLS"):
                        proxy._resolve_88zhibo_direct(
                            "880106", _source_id(links[1]), source_links=links)

                fetch_script.assert_called_once_with(loader_url, page_url)

    def test_independent_embed_route_without_static_hls_never_returns_page_url_as_stream(self):
        label = "English-ESPN+ (HD)"
        page_url = "https://embed.st/embed/admin/ppv-example-match/1"
        source_link = {"name": label, "url": page_url}
        source_body = _source_response([source_link], match_id="880106")
        page = "<html><body>no static stream URL</body></html>"

        def fake_fetch(url, **kwargs):
            return source_body if url.endswith("/source") else page

        with mock.patch.object(proxy, "fetch_url", side_effect=fake_fetch):
            with self.assertRaisesRegex(ValueError, "没有可静态解析的 HLS"):
                proxy._resolve_88zhibo_direct("880106", _source_id(source_link))

    def test_stream_allowlist_rejects_legacy_sources_without_resolving(self):
        with mock.patch.object(proxy, "_resolve_88zhibo_direct") as resolve:
            for src in ("bb", "plu", "qqlive100", "espn_plus"):
                with self.subTest(src=src):
                    payload, cached = proxy.resolve_88zhibo_stream("880104", src)
                    self.assertFalse(cached)
                    self.assertIsNone(payload["url"])
                    self.assertEqual("unsupported_source", payload["error"])
            resolve.assert_not_called()

    def test_success_is_cached_and_fresh_bypasses_cache_with_referer_probe(self):
        cache_key = "migu-880105"
        previous = proxy.STREAM_CACHE.pop(cache_key, None)
        stream_url = "https://media.example/live/cache-contract.m3u8"
        embed_referer = "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fcache-contract.m3u8"
        try:
            with mock.patch.object(proxy, "_resolve_88zhibo_direct", return_value=(stream_url, embed_referer, "线路migu")) as resolve, \
                    mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
                first, first_cached = proxy.resolve_88zhibo_stream("880105", "migu", fresh=True)
                second, second_cached = proxy.resolve_88zhibo_stream("880105", "migu")
                third, third_cached = proxy.resolve_88zhibo_stream("880105", "migu", fresh=True)

            self.assertFalse(first_cached)
            self.assertTrue(second_cached)
            self.assertFalse(third_cached)
            self.assertEqual(stream_url, first["url"])
            self.assertEqual(embed_referer, first["referer"])
            self.assertEqual("线路migu", first["name"])
            self.assertEqual(first, second)
            self.assertEqual(first, third)
            self.assertEqual(2, resolve.call_count)
            self.assertEqual(2, probe.call_count)
            probe.assert_called_with(stream_url, embed_referer)
        finally:
            proxy.STREAM_CACHE.pop(cache_key, None)
            if previous is not None:
                proxy.STREAM_CACHE[cache_key] = previous


class _ProbeResponse:
    def __init__(self, status, body, content_type="application/octet-stream"):
        self.status = status
        self.body = body
        self.headers = {"Content-Type": content_type}

    def read(self, amount=-1, decode_content=False):
        return self.body if amount is None or amount < 0 else self.body[:amount]

    def release_conn(self):
        pass


class ZhiBo88PlayableProbeTest(unittest.TestCase):
    def _run_probe(self, url, responses, referer=None):
        calls = []

        def open_upstream(request_url, headers, **_kwargs):
            calls.append((request_url, headers))
            status, body, content_type = responses.get(
                request_url, (404, b"", "text/plain"),
            )
            return _ProbeResponse(status, body, content_type), request_url

        with mock.patch.object(proxy, "_blocked_internal_url", return_value=False), \
                mock.patch.object(proxy, "_relay_strategies", return_value=[{"Referer": "fixture"}]), \
                mock.patch.object(proxy, "_open_upstream", side_effect=open_upstream):
            return proxy._probe_88z_hls_playable(url, referer), calls

    def test_media_playlist_requires_recent_segment_and_preserves_referer(self):
        manifest = "https://media.example/live/index.m3u8"
        segment = "https://media.example/live/segment-2.ts"
        stream_referer = "https://play.88player.top/m3u8.html?fixture=1"
        result, calls = self._run_probe(manifest, {
            manifest: (200, b"#EXTM3U\n#EXTINF:6,\nsegment-1.ts\n#EXTINF:6,\nsegment-2.ts\n", "application/vnd.apple.mpegurl"),
            segment: (200, b"T" * 256, "video/mp2t"),
        }, stream_referer)

        self.assertTrue(result)
        self.assertEqual([manifest, segment], [call[0] for call in calls])
        self.assertTrue(all(call[1]["Referer"] == "fixture" for call in calls))

    def test_master_playlist_checks_child_manifest_and_media_segment(self):
        master = "https://media.example/live/master.m3u8"
        child = "https://media.example/live/720/index.m3u8"
        segment = "https://media.example/live/720/seg.ts"
        result, calls = self._run_probe(master, {
            master: (200, b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\n720/index.m3u8\n", "application/vnd.apple.mpegurl"),
            child: (200, b"#EXTM3U\n#EXTINF:6,\nseg.ts\n", "application/vnd.apple.mpegurl"),
            segment: (200, b"S" * 256, "video/mp2t"),
        })

        self.assertTrue(result)
        self.assertEqual([master, child, segment], [call[0] for call in calls])

    def test_html_error_page_and_missing_media_segment_are_not_playable(self):
        manifest = "https://media.example/live/index.m3u8"
        html_result, _ = self._run_probe(manifest, {
            manifest: (200, b"<!doctype html><html>blocked</html>", "text/html"),
        })
        dead_segment_result, _ = self._run_probe(manifest, {
            manifest: (200, b"#EXTM3U\n#EXTINF:6,\nmissing.ts\n", "application/vnd.apple.mpegurl"),
        })

        self.assertFalse(html_result)
        self.assertFalse(dead_segment_result)

    def test_encrypted_playlist_requires_a_fetchable_key(self):
        manifest = "https://media.example/live/index.m3u8"
        key = "https://media.example/live/key.bin"
        segment = "https://media.example/live/segment.ts"
        playlist = b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key.bin"\n#EXTINF:6,\nsegment.ts\n'
        good_result, good_calls = self._run_probe(manifest, {
            manifest: (200, playlist, "application/vnd.apple.mpegurl"),
            key: (200, b"K" * 16, "application/octet-stream"),
            segment: (200, b"S" * 256, "video/mp2t"),
        })
        missing_key_result, _ = self._run_probe(manifest, {
            manifest: (200, playlist, "application/vnd.apple.mpegurl"),
        })

        self.assertTrue(good_result)
        self.assertEqual([manifest, key, segment], [call[0] for call in good_calls])
        self.assertFalse(missing_key_result)

    def test_manifest_rewrite_preserves_88player_embed_referer(self):
        manifest_url = "https://media.example/live/master.m3u8"
        embed_referer = "https://play.88player.top/m3u8.html?url=https%3A%2F%2Fmedia.example%2Flive%2Fmaster.m3u8"
        response = mock.Mock(status=200, data=b"#EXTM3U\nchild.m3u8\n")
        response.headers = {"Content-Type": "application/vnd.apple.mpegurl"}

        with mock.patch.object(proxy, "_open_upstream", return_value=(response, manifest_url)):
            status, _content_type, body, error, is_m3u8 = proxy.relay_url(manifest_url, embed_referer)

        self.assertEqual(200, status)
        self.assertIsNone(error)
        self.assertTrue(is_m3u8)
        rewritten = body.decode("utf-8").splitlines()[-1]
        params = proxy.parse_qs(proxy.urlsplit(rewritten).query)
        self.assertEqual(embed_referer, params["ref"][0])
        self.assertEqual("https://media.example/live/child.m3u8", params["u"][0])


class ZhiBo88StreamBudgetTest(unittest.TestCase):
    def setUp(self):
        self.old_slots = proxy._football_stream_slots
        self.old_scan_decrypt_slots = proxy._android_scan_decrypt_slots
        self.old_budget = proxy.FOOTBALL_STREAMS_WAIT_BUDGET
        self.old_max_wait = proxy.FOOTBALL_STREAMS_MAX_WAIT
        proxy._stream_complete_resume.clear()

    def tearDown(self):
        proxy._football_stream_slots = self.old_slots
        proxy._android_scan_decrypt_slots = self.old_scan_decrypt_slots
        proxy.FOOTBALL_STREAMS_WAIT_BUDGET = self.old_budget
        proxy.FOOTBALL_STREAMS_MAX_WAIT = self.old_max_wait
        proxy._stream_complete_resume.clear()

    @staticmethod
    def _links():
        return [
            {"name": "线路A2", "url": "https://play.example/a2"},
            {"name": "线路migu", "url": "https://play.example/migu"},
        ]

    def test_android_complete_scan_runs_up_to_eight_resolvers(self):
        links = [
            {"name": "线路%d" % index, "url": "https://play.example/%d" % index}
            for index in range(5)
        ]
        state_lock = threading.Lock()
        active = 0
        peak = 0
        calls = []

        def resolve(_match_id, src, _fresh, _links):
            nonlocal active, peak
            with state_lock:
                active += 1
                peak = max(peak, active)
                calls.append(src)
            time.sleep(0.03)
            with state_lock:
                active -= 1
            return {"url": "https://media.example/%s.m3u8" % src}, False

        proxy._football_stream_slots = threading.BoundedSemaphore(16)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 2.0
        with mock.patch.object(proxy, "ANDROID_MODE", True), \
                mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
            payload, _ = proxy._resolve_88zhibo_streams_uncached(
                "880790", True, complete=True)

        self.assertEqual(5, peak)
        self.assertEqual(5, len(calls))
        self.assertEqual(5, len(payload["sources"]))
        self.assertTrue(payload["complete"])
        self.assertFalse(payload["retryable"])

    def test_android_complete_scan_runs_eight_resolvers_for_a_large_list(self):
        links = [
            {"name": "线路%d" % index, "url": "https://play.example/%d" % index}
            for index in range(12)
        ]
        state_lock = threading.Lock()
        active = 0
        peak = 0

        def resolve(_match_id, src, _fresh, _links):
            nonlocal active, peak
            with state_lock:
                active += 1
                peak = max(peak, active)
            time.sleep(0.05)
            with state_lock:
                active -= 1
            return {"url": "https://media.example/%s.m3u8" % src}, False

        proxy._football_stream_slots = threading.BoundedSemaphore(16)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 2.0
        with mock.patch.object(proxy, "ANDROID_MODE", True), \
                mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
            payload, _ = proxy._resolve_88zhibo_streams_uncached(
                "880792", True, complete=True)

        self.assertEqual(8, peak)
        self.assertEqual(12, len(payload["sources"]))
        self.assertTrue(payload["complete"])

    def test_complete_scan_lock_does_not_block_a_quick_scan(self):
        match_id = "880791"
        complete_started = threading.Event()
        release_complete = threading.Event()
        quick_result = {}
        quick_source = self._links()[0]

        def complete_uncached(*_args, **_kwargs):
            complete_started.set()
            release_complete.wait(5)
            return {"url": None, "sources": [], "complete": False,
                    "retryable": True, "error": "线路补搜未完成"}, False

        def quick_uncached(*_args, **_kwargs):
            return {"url": "https://media.example/quick.m3u8", "player": "m3u8",
                    "source": _source_id(quick_source), "name": quick_source["name"],
                    "referer": quick_source["url"], "sources": [],
                    "error": None, "retryable": False, "complete": False}, False

        proxy._stream_all_cache.clear()
        proxy._stream_all_locks.clear()
        proxy._stream_complete_locks.clear()
        try:
            with mock.patch.object(
                    proxy, "_resolve_88zhibo_streams_uncached",
                    side_effect=complete_uncached,
            ), mock.patch.object(proxy, "ANDROID_MODE", True):
                complete = threading.Thread(
                    target=proxy.resolve_88zhibo_streams,
                    args=(match_id,), kwargs={"complete": True}, daemon=True)
                complete.start()
                self.assertTrue(complete_started.wait(1))

                started = time.monotonic()
                with mock.patch.object(
                        proxy, "_resolve_88zhibo_streams_uncached",
                        side_effect=quick_uncached,
                ):
                    payload, cached = proxy.resolve_88zhibo_streams(
                        match_id, fresh=True)
                elapsed = time.monotonic() - started

            self.assertLess(elapsed, 1.0)
            self.assertFalse(cached)
            self.assertEqual("https://media.example/quick.m3u8", payload["url"])
        finally:
            release_complete.set()
            complete.join(timeout=2)
            proxy._stream_all_cache.clear()
            proxy._stream_all_locks.clear()
            proxy._stream_complete_locks.clear()

    def test_scan_decrypt_reserves_one_webview_slot_for_playback(self):
        page_url = "https://player.example/paps.html?id=opaque"
        page = '<script>var originalUrl="https://media.example/live/domestic.m3u8"</script>'
        proxy._android_scan_decrypt_slots = threading.BoundedSemaphore(2)
        state_lock = threading.Lock()
        thread_state = threading.local()
        active = {"scan": 0, "playback": 0}
        peak = 0
        two_scans_active = threading.Event()
        release_scans = threading.Event()

        def decrypt_request(_request):
            nonlocal peak
            kind = "scan" if getattr(thread_state, "scan", False) else "playback"
            with state_lock:
                active[kind] += 1
                peak = max(peak, sum(active.values()))
                if active["scan"] >= 2:
                    two_scans_active.set()
            try:
                if kind == "scan":
                    release_scans.wait(5)
                return "https://media.example/live/domestic.m3u8"
            finally:
                with state_lock:
                    active[kind] -= 1

        def scan_decrypt():
            thread_state.scan = True
            token = proxy._ANDROID_SCAN_DECRYPT.set(True)
            deadline = proxy._ANDROID_SCAN_DEADLINE.set(time.monotonic() + 5)
            try:
                return proxy._88z_android_decrypt(page, page_url, "880785")
            finally:
                proxy._ANDROID_SCAN_DEADLINE.reset(deadline)
                proxy._ANDROID_SCAN_DECRYPT.reset(token)

        workers = [threading.Thread(target=scan_decrypt) for _ in range(4)]
        with mock.patch.object(proxy, "ANDROID_MODE", True), \
                mock.patch.object(proxy, "_88z_android_decrypt_request",
                                  side_effect=decrypt_request):
            for worker in workers:
                worker.start()
            try:
                self.assertTrue(two_scans_active.wait(2))
                # 前台续签不经过扫描闸，必须能与两个后台扫描同时进入解密桥。
                playback = proxy._88z_android_decrypt(page, page_url, "880785")
                self.assertEqual(3, peak)
                # 另外两个扫描任务仍在排队，不能挤掉前台续签的第三个槽。
                with state_lock:
                    self.assertEqual(2, active["scan"])
            finally:
                release_scans.set()
                for worker in workers:
                    worker.join(timeout=5)

        self.assertEqual("https://media.example/live/domestic.m3u8", playback)
        self.assertTrue(all(not worker.is_alive() for worker in workers))
        self.assertTrue(proxy._android_scan_decrypt_slots.acquire(timeout=1))
        self.assertTrue(proxy._android_scan_decrypt_slots.acquire(timeout=1))
        proxy._android_scan_decrypt_slots.release()
        proxy._android_scan_decrypt_slots.release()

    def test_scan_decrypt_timeout_is_busy_not_a_dead_route(self):
        match_id = "880786"
        links = [{"name": "线路A2", "url": "https://play.example/a2"}]
        source_id = _source_id(links[0])
        key = "%s-%s" % (source_id, match_id)
        previous = proxy.STREAM_CACHE.pop(key, None)
        try:
            proxy.STREAM_CACHE[key] = {
                "ts": time.time(), "link": links[0]["url"],
                "verified_at": time.monotonic(),
                "data": {"url": "https://media.example/good.m3u8"},
            }
            with mock.patch.object(proxy, "ANDROID_MODE", True), \
                    mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                    mock.patch.object(proxy, "_resolve_88zhibo_direct",
                                      side_effect=proxy._AndroidDecryptBusy("线路解密繁忙")), \
                    mock.patch.object(proxy, "_probe_88z_hls_playable") as probe:
                scan_token = proxy._ANDROID_SCAN_DECRYPT.set(True)
                busy_token = proxy._ANDROID_SCAN_DECRYPT_BUSY.set(False)
                try:
                    failed, cached = proxy.resolve_88zhibo_stream(
                        match_id, source_id, fresh=True, source_links=links)
                finally:
                    proxy._ANDROID_SCAN_DECRYPT_BUSY.reset(busy_token)
                    proxy._ANDROID_SCAN_DECRYPT.reset(scan_token)

            self.assertFalse(cached)
            self.assertIsNone(failed["url"])
            self.assertFalse(probe.called)
            # 名额争用没有完成真实探测：探测前的成功必须保留。
            self.assertEqual("https://media.example/good.m3u8",
                             proxy.STREAM_CACHE[key]["data"]["url"])
        finally:
            proxy.STREAM_CACHE.pop(key, None)
            if previous is not None:
                proxy.STREAM_CACHE[key] = previous

    def test_busy_scan_route_keeps_the_scan_incomplete(self):
        links = self._links()
        source_ids = _source_ids(links)
        proxy._football_stream_slots = threading.BoundedSemaphore(2)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 0.05

        def resolve(_match_id, src, _fresh, _links):
            if src == source_ids[1]:
                # 与真实异常路径一致：扫描任务线程标记「解密名额繁忙」。
                proxy._ANDROID_SCAN_DECRYPT_BUSY.set(True)
                return {"url": None, "error": "线路解密繁忙"}, False
            return {"url": "https://media.example/a2.m3u8"}, False

        with mock.patch.object(proxy, "ANDROID_MODE", True), \
                mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
            payload, _ = proxy._resolve_88zhibo_streams_uncached(
                "880784", True, complete=True)

        self.assertEqual(
            [source_ids[0]], [item["source"] for item in payload["sources"]])
        self.assertFalse(payload["complete"])
        self.assertTrue(payload["retryable"])
        self.assertIn("补搜未完成", payload["error"])

    def test_non_android_complete_scan_keeps_the_existing_worker_limit(self):
        links = [
            {"name": "线路%d" % index, "url": "https://play.example/%d" % index}
            for index in range(10)
        ]
        state_lock = threading.Lock()
        active = 0
        peak = 0

        def resolve(_match_id, src, _fresh, _links):
            nonlocal active, peak
            with state_lock:
                active += 1
                peak = max(peak, active)
            time.sleep(0.03)
            with state_lock:
                active -= 1
            return {"url": "https://media.example/%s.m3u8" % src}, False

        proxy._football_stream_slots = threading.BoundedSemaphore(16)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 2.0
        with mock.patch.object(proxy, "ANDROID_MODE", False), \
                mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
            payload, _ = proxy._resolve_88zhibo_streams_uncached(
                "880789", True, complete=True)

        self.assertEqual(8, peak)
        self.assertEqual(10, len(payload["sources"]))
        self.assertTrue(payload["complete"])

    def test_complete_scan_does_not_reuse_a_success_for_a_rotated_source_link(self):
        match_id = "880788"
        cached_item = {
            "name": "线路A2",
            "url": "https://play.example/a2?token=old&quality=hd",
        }
        rotated_item = {
            "name": "线路A2",
            "url": "https://play.example/a2?token=new&quality=hd",
        }
        source_id = _source_id(cached_item)
        self.assertEqual(source_id, _source_id(rotated_item))
        key = "%s-%s" % (source_id, match_id)
        previous = proxy.STREAM_CACHE.pop(key, None)
        try:
            proxy.STREAM_CACHE[key] = {
                "ts": time.time(), "link": cached_item["url"],
                "verified_at": time.monotonic(),
                "data": {"url": "https://media.example/old.m3u8"},
            }
            with mock.patch.object(
                    proxy, "_88z_source_links",
                    return_value=[rotated_item],
            ), mock.patch.object(
                    proxy, "resolve_88zhibo_stream",
                    return_value=({"url": "https://media.example/new.m3u8"}, False),
            ) as resolve:
                payload, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True)

            resolve.assert_called_once()
            self.assertEqual(["https://media.example/new.m3u8"],
                             [source["url"] for source in payload["sources"]])
            self.assertTrue(payload["complete"])
        finally:
            proxy.STREAM_CACHE.pop(key, None)
            if previous is not None:
                proxy.STREAM_CACHE[key] = previous

    def test_android_complete_scan_uses_fixed_request_and_resume_budgets(self):
        self.assertEqual(8, proxy.STREAMS_RESOLVE_MAX_WORKERS)
        self.assertEqual(2, proxy.ANDROID_STREAMS_SCAN_DECRYPT_MAX)
        self.assertEqual(110.0, proxy.ANDROID_STREAMS_COMPLETE_MAX_WAIT)
        self.assertEqual(60.0, proxy.ANDROID_STREAMS_COMPLETE_RESUME_MAX_WAIT)
        self.assertLess(
            proxy.ANDROID_STREAMS_COMPLETE_RESUME_MAX_WAIT,
            proxy.ANDROID_STREAMS_COMPLETE_MAX_WAIT)

    def test_android_complete_resume_only_runs_unfinished_routes(self):
        match_id = "880793"
        links = [
            {"name": "线路%d" % index, "url": "https://play.example/%d" % index}
            for index in range(4)
        ]
        source_ids = _source_ids(links)
        first_release = threading.Event()
        second_release = threading.Event()
        calls = []

        def resolve(_match_id, src, _fresh, _links):
            calls.append(src)
            if src == source_ids[0]:
                return {"url": "https://media.example/fast.m3u8"}, False
            if src == source_ids[1]:
                return {"url": None, "error": "dead"}, False
            if src == source_ids[2]:
                first_release.wait(2)
            else:
                second_release.wait(2)
            return {"url": "https://media.example/%s.m3u8" % src}, False

        proxy._football_stream_slots = threading.BoundedSemaphore(16)
        try:
            with mock.patch.object(proxy, "ANDROID_MODE", True), \
                    mock.patch.object(proxy, "_88z_source_links", return_value=links) as source_links, \
                    mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
                first, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True,
                    deadline=time.monotonic() + 0.1)
                self.assertFalse(first["complete"])
                self.assertTrue(first["retryable"])
                self.assertEqual(
                    [source_ids[0]], [item["source"] for item in first["sources"]])
                self.assertEqual(4, len(calls))

                second_release.set()
                second, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True, resume=True)
            self.assertTrue(second["complete"])
            self.assertFalse(second["retryable"])
            self.assertEqual(
                [source_ids[0], source_ids[2], source_ids[3]],
                [item["source"] for item in second["sources"]])
            # 第二轮没有重读清单，也没有再次探测已经成功或失败的线路。
            self.assertEqual(1, source_links.call_count)
            self.assertEqual(4, len(calls))
        finally:
            first_release.set()
            second_release.set()

    def test_complete_scan_does_not_revive_a_route_that_just_failed(self):
        links = self._links()
        match_id = "880798"
        source_ids = _source_ids(links)
        keys = ["%s-%s" % (source_id, match_id) for source_id in source_ids]
        previous = {key: proxy.STREAM_CACHE.pop(key, None) for key in keys}
        try:
            proxy.STREAM_CACHE[keys[1]] = {
                "ts": time.time(), "link": links[1]["url"],
                "verified_at": time.monotonic(),
                "data": {"url": "https://media.example/good.m3u8"},
            }
            # 先让真实单线入口完成一次探测并失败：旧成功必须立即作废。
            with mock.patch.object(
                    proxy, "_resolve_88zhibo_direct",
                    side_effect=ValueError("dead")) as resolve:
                failed, cached = proxy.resolve_88zhibo_stream(
                    match_id, source_ids[1], fresh=True, source_links=links)
            self.assertFalse(cached)
            self.assertIsNone(failed["url"])
            self.assertEqual(1, resolve.call_count)
            self.assertNotIn(keys[1], proxy.STREAM_CACHE)

            with mock.patch.object(proxy, "_88z_source_links", return_value=links) as source_links, \
                    mock.patch.object(
                        proxy, "_resolve_88zhibo_direct",
                        side_effect=ValueError("dead"),
                    ) as resolve, mock.patch.object(proxy, "_probe_88z_hls_playable") as probe:
                payload, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True)
            self.assertEqual(2, resolve.call_count)
            self.assertTrue(source_links.called)
            self.assertFalse(probe.called)
            self.assertNotIn(keys[1], proxy.STREAM_CACHE)
        finally:
            for key in keys:
                proxy.STREAM_CACHE.pop(key, None)
                if previous[key] is not None:
                    proxy.STREAM_CACHE[key] = previous[key]

        # 两条线路都在本次扫描里探活并失败：缓存里的旧成功不得把它们复活，
        # 否则播放器会切到一条刚刚确认已死的线路（表现为反复 A→B→A）。
        self.assertEqual([], payload["sources"])
        self.assertTrue(payload["complete"])
        self.assertFalse(payload["retryable"])

    def test_complete_scan_reuses_only_a_recent_success_for_the_current_source_link(self):
        links = self._links()
        source_ids = _source_ids(links)
        release = threading.Event()
        proxy._football_stream_slots = threading.BoundedSemaphore(2)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 0.05
        match_id = "880797"
        keys = ["%s-%s" % (source_id, match_id) for source_id in source_ids]
        previous = {key: proxy.STREAM_CACHE.pop(key, None) for key in keys}
        hit = {
            "ts": time.time(), "link": links[0]["url"],
            "verified_at": time.monotonic(),
            "data": {"url": "https://media.example/good.m3u8"},
        }
        resolve_calls = []

        def resolve(_match_id, src, _fresh, _links):
            resolve_calls.append(src)
            if src == source_ids[1]:
                release.wait(2)  # 本次扫描预算内不返回 → 属于「未完成」而非「已失败」
            return {"url": None, "error": "dead"}, False

        try:
            proxy.STREAM_CACHE[keys[0]] = hit
            with mock.patch.object(proxy, "ANDROID_MODE", True), \
                    mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                    mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
                # 同一源站链接的近期成功直接完成该线路，不再进入解析 worker。
                payload, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True,
                    deadline=time.monotonic() + 0.05)
                self.assertEqual(
                    [source_ids[0]], [s["source"] for s in payload["sources"]])
                self.assertFalse(payload["complete"])
                self.assertTrue(payload["retryable"])
                self.assertEqual([source_ids[1]], resolve_calls)

                # 超过 30 秒的旧成功同样不复用。
                hit["verified_at"] -= 31
                stale, _ = proxy._resolve_88zhibo_streams_uncached(
                    match_id, True, complete=True,
                    deadline=time.monotonic() + 0.05)
                self.assertEqual([], stale["sources"])
                self.assertFalse(stale["complete"])
                self.assertTrue(stale["retryable"])
        finally:
            release.set()
            for key in keys:
                proxy.STREAM_CACHE.pop(key, None)
                if previous[key] is not None:
                    proxy.STREAM_CACHE[key] = previous[key]

    def test_dynamic_source_id_cache_requires_the_current_source_link(self):
        match_id = "880796"
        cached_item = {
            "name": "线路A2",
            "url": "https://play.example/a2?token=old&quality=hd",
        }
        rotated_item = {
            "name": "线路A2",
            "url": "https://play.example/a2?token=new&quality=hd",
        }
        source_id = _source_id(cached_item)
        self.assertEqual(source_id, _source_id(rotated_item))
        key = "%s-%s" % (source_id, match_id)
        cached_link = cached_item["url"]
        rotated_link = rotated_item["url"]
        cached = {
            "ts": time.time(), "verified_at": time.monotonic(), "link": cached_link,
            "data": {"url": "https://media.example/stale.m3u8", "player": "m3u8",
                     "source": source_id, "name": "线路A2", "referer": cached_link,
                     "error": None},
        }

        def run(current_link):
            with mock.patch.dict(proxy.STREAM_CACHE, {key: dict(cached)}), \
                    mock.patch.object(
                        proxy, "_88z_source_links",
                        return_value=[{"name": "线路A2", "url": current_link}],
                    ), mock.patch.object(
                        proxy, "_resolve_88zhibo_direct",
                        return_value=("https://media.example/fresh.m3u8", current_link, "线路A2"),
                    ) as resolve, mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
                payload, is_cached = proxy.resolve_88zhibo_stream(match_id, source_id)
            return payload, is_cached, resolve

        payload, is_cached, resolve = run(cached_link)
        self.assertTrue(is_cached)
        self.assertEqual("https://media.example/stale.m3u8", payload["url"])
        resolve.assert_not_called()

        # 签名轮换不改变稳定 ID，但当前源站链接已经变化：旧播放结果必须重新解析。
        payload, is_cached, resolve = run(rotated_link)
        self.assertFalse(is_cached)
        self.assertEqual("https://media.example/fresh.m3u8", payload["url"])
        resolve.assert_called_once()

    def test_incomplete_complete_scan_is_retryable_and_never_cached(self):
        match_id = "880795"
        release = threading.Event()
        proxy._football_stream_slots = threading.BoundedSemaphore(2)
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 0.05
        proxy._stream_all_cache.clear()

        def resolve(_match_id, _src, _fresh, _links):
            release.wait(2)
            return {"url": None, "error": "dead"}, False

        try:
            with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                    mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
                payload, cached = proxy.resolve_88zhibo_streams(match_id, complete=True)
        finally:
            release.set()
            proxy._stream_all_cache.clear()

        self.assertFalse(cached)
        self.assertEqual([], payload["sources"])
        self.assertFalse(payload["complete"])
        self.assertTrue(payload["retryable"])
        self.assertIn("补搜未完成", payload["error"])

    def test_complete_scan_refetches_the_cached_source_list(self):
        match_id = "880794"
        proxy._88z_source_links_cache.clear()
        try:
            with mock.patch.object(
                proxy, "fetch_url",
                return_value=_source_response(self._links(), match_id=match_id),
            ) as fetch, mock.patch.object(
                proxy, "resolve_88zhibo_stream", return_value=({"url": None}, False)
            ):
                proxy._resolve_88zhibo_streams_uncached(match_id, False)
                proxy._resolve_88zhibo_streams_uncached(match_id, False, complete=True)
            # 快速扫描可复用 20 秒清单；完整补搜必须重新读取源站，漏掉新增线路就是「信号源不全」。
            self.assertEqual(2, fetch.call_count)
        finally:
            proxy._88z_source_links_cache.clear()

    def test_complete_scan_reports_list_failure_instead_of_reusing_stale_sources(self):
        match_id = "880793"
        proxy._stream_all_cache.clear()
        proxy._88z_source_links_cache.clear()
        try:
            with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                    mock.patch.object(
                        proxy, "resolve_88zhibo_stream",
                        return_value=({
                            "url": "https://media.example/live.m3u8", "player": "m3u8",
                            "source": _source_id(self._links()[0]), "name": "线路A2",
                            "referer": "https://play.example/a2", "error": None,
                        }, False),
                    ):
                proxy.resolve_88zhibo_streams(match_id)
            proxy._stream_all_cache[match_id]["ts"] -= proxy.STREAM_ALL_FRESH_COALESCE + 1

            with mock.patch.object(
                proxy, "_88z_source_links", side_effect=ValueError("HTTP 429")
            ), mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
                payload, cached = proxy.resolve_88zhibo_streams(match_id, complete=True)
        finally:
            proxy._stream_all_cache.clear()
            proxy._88z_source_links_cache.clear()

        self.assertFalse(cached)
        self.assertFalse(payload.get("stale"))
        self.assertEqual([], payload["sources"])
        self.assertFalse(payload["complete"])
        self.assertTrue(payload["retryable"])
        self.assertFalse(probe.called)

    def test_complete_scan_drains_later_batches_and_includes_slow_routes(self):
        links = self._links() + [{"name": "线路Q3", "url": "https://play.example/q3"}]
        source_ids = _source_ids(links)
        proxy._football_stream_slots = threading.BoundedSemaphore(1)
        proxy.FOOTBALL_STREAMS_WAIT_BUDGET = 0.03
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 1.0

        def resolve(_match_id, src, _fresh, _links):
            if src == source_ids[1]:
                time.sleep(0.1)
            return {"url": "https://media.example/" + src + ".m3u8"}, False

        with mock.patch.object(proxy, "_88z_source_links", return_value=links), mock.patch.object(
            proxy, "resolve_88zhibo_stream", side_effect=resolve
        ):
            first, _ = proxy.resolve_88zhibo_streams("880799", fresh=True)
            # The slow job from the first response still owns its slot until it exits.
            self.assertTrue(proxy._football_stream_slots.acquire(timeout=1))
            proxy._football_stream_slots.release()
            full, cached = proxy.resolve_88zhibo_streams("880799", complete=True)
        self.assertEqual(
            [source_ids[0]], [item["source"] for item in first["sources"]])
        self.assertFalse(cached)
        self.assertEqual(
            source_ids, [source["source"] for source in full["sources"]])

    def test_fast_playable_route_returns_without_waiting_for_slow_dead_route(self):
        release_slow = threading.Event()
        slow_started = threading.Event()
        slow_finished = threading.Event()
        links = self._links()
        source_ids = _source_ids(links)
        proxy._football_stream_slots = threading.BoundedSemaphore(2)
        proxy.FOOTBALL_STREAMS_WAIT_BUDGET = 0.08
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 0.4

        def resolve(_match_id, src, _fresh, _links):
            if src == source_ids[0]:
                return {"url": "https://media.example/fast.m3u8"}, False
            slow_started.set()
            release_slow.wait(2)
            slow_finished.set()
            return {"url": None, "error": "dead"}, False

        try:
            started = time.monotonic()
            with mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                    mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
                payload, cached = proxy.resolve_88zhibo_streams("880777", fresh=True)
            elapsed = time.monotonic() - started

            self.assertFalse(cached)
            self.assertEqual(
                [source_ids[0]], [item["source"] for item in payload["sources"]])
            self.assertTrue(slow_started.is_set())
            self.assertFalse(slow_finished.is_set())
            self.assertLess(elapsed, 0.35)
        finally:
            release_slow.set()
            self.assertTrue(slow_finished.wait(1))

    def test_route_that_succeeds_after_quick_window_is_still_returned(self):
        allow_success = threading.Event()
        route_started = threading.Event()
        request_finished = threading.Event()
        result = {}
        links = self._links()
        source_ids = _source_ids(links)
        proxy._football_stream_slots = threading.BoundedSemaphore(1)
        proxy.FOOTBALL_STREAMS_WAIT_BUDGET = 0.06
        proxy.FOOTBALL_STREAMS_MAX_WAIT = 0.6

        def resolve(_match_id, _src, _fresh, _links):
            route_started.set()
            allow_success.wait(2)
            return {"url": "https://media.example/slow-but-playable.m3u8"}, False

        def call_endpoint():
            with mock.patch.object(proxy, "_88z_source_links", return_value=links), \
                    mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
                result["payload"] = proxy.resolve_88zhibo_streams("880778", fresh=True)[0]
            request_finished.set()

        worker = threading.Thread(target=call_endpoint, daemon=True)
        worker.start()
        try:
            self.assertTrue(route_started.wait(1))
            time.sleep(0.12)  # Longer than the scaled quick window above.
            self.assertFalse(request_finished.is_set())
            allow_success.set()
            self.assertTrue(request_finished.wait(1))
            # The second route can use the first route's released slot during the grace period.
            self.assertEqual(
                source_ids,
                [source["source"] for source in result["payload"]["sources"]])
            self.assertIsNone(result["payload"]["error"])
        finally:
            allow_success.set()
            worker.join(timeout=1)

    def test_saturated_resolver_reports_retryable_busy(self):
        proxy._football_stream_slots = threading.BoundedSemaphore(0)
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()):
            payload, cached = proxy.resolve_88zhibo_streams("880779", fresh=True)

        self.assertFalse(cached)
        self.assertEqual([], payload["sources"])
        self.assertTrue(payload["retryable"])
        self.assertIn("繁忙", payload["error"])


class ZhiBo88StreamAllCacheTest(unittest.TestCase):
    """src=all 的短缓存 / 单飞 / 失败回退契约（2026-10-17「经常找不到可用信号源」）。"""

    MATCH = "880801"

    def setUp(self):
        proxy._stream_all_cache.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()

    def tearDown(self):
        proxy._stream_all_cache.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()

    def _clear_stream_cache(self):
        for key in list(proxy.STREAM_CACHE):
            if key.endswith("-" + self.MATCH):
                proxy.STREAM_CACHE.pop(key, None)

    @staticmethod
    def _links():
        return [
            {"name": "线路A2", "url": "https://media.example/live/a2.m3u8"},
            {"name": "线路Q3", "url": "https://media.example/live/q3.m3u8"},
        ]

    def _age_all_cache(self, seconds):
        """把本场缓存时间戳往前拨，模拟「若干秒之后」的请求。"""
        proxy._stream_all_cache[self.MATCH]["ts"] -= seconds

    def test_repeat_open_reuses_recent_list_without_reprobing_upstream(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()) as links, \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
            first, first_cached = proxy.resolve_88zhibo_streams(self.MATCH)
            second, second_cached = proxy.resolve_88zhibo_streams(self.MATCH)

        self.assertFalse(first_cached)
        self.assertTrue(second_cached)
        self.assertEqual(first, second)
        self.assertEqual(1, links.call_count)     # 第二次打开不再打源站清单
        self.assertEqual(2, probe.call_count)     # 也没有再探测上游

    def test_fresh_request_bypasses_the_short_cache(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()) as links, \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            proxy.resolve_88zhibo_streams(self.MATCH)
            # 模拟「几秒之后」：越过 fresh 合并窗口，fresh=1 必须重新解析。
            self._age_all_cache(proxy.STREAM_ALL_FRESH_COALESCE + 1)
            payload, cached = proxy.resolve_88zhibo_streams(self.MATCH, fresh=True)

        self.assertFalse(cached)
        self.assertEqual(["线路A2", "线路Q3"], [item["name"] for item in payload["sources"]])
        self.assertEqual(2, links.call_count)

    def test_fresh_requests_inside_the_coalesce_window_share_one_resolve(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()) as links, \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
            first, first_cached = proxy.resolve_88zhibo_streams(self.MATCH)
            second, second_cached = proxy.resolve_88zhibo_streams(self.MATCH, fresh=True)

        self.assertFalse(first_cached)
        self.assertTrue(second_cached)
        self.assertEqual(first, second)
        self.assertEqual(1, links.call_count)   # 连点重试不再叠加成第二次解析
        self.assertEqual(2, probe.call_count)

    def test_list_read_failure_reuses_last_good_sources_instead_of_going_empty(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            proxy.resolve_88zhibo_streams(self.MATCH)

        self._age_all_cache(proxy.STREAM_ALL_FRESH_COALESCE + 1)
        with mock.patch.object(proxy, "_88z_source_links", side_effect=ValueError("HTTP 429")), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
            payload, cached = proxy.resolve_88zhibo_streams(self.MATCH, fresh=True)

        self.assertTrue(cached)
        self.assertTrue(payload["stale"])
        self.assertEqual(["线路A2", "线路Q3"], [item["name"] for item in payload["sources"]])
        self.assertFalse(probe.called)

    def test_every_route_dead_is_still_reported_as_no_signal(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            proxy.resolve_88zhibo_streams(self.MATCH)

        self._age_all_cache(proxy.STREAM_ALL_FRESH_COALESCE + 1)
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=False):
            payload, cached = proxy.resolve_88zhibo_streams(self.MATCH, fresh=True)

        self.assertFalse(cached)
        self.assertEqual([], payload["sources"])
        self.assertFalse(payload.get("stale"))
        self.assertFalse(payload["retryable"])

    def test_source_link_list_is_shared_across_calls_for_the_same_match(self):
        with mock.patch.object(
                proxy, "fetch_url",
                return_value=_source_response(self._links(), match_id="880802"),
        ) as fetch:
            first = proxy._88z_source_links("880802")
            second = proxy._88z_source_links("880802")

        self.assertEqual(self._links(), first)
        self.assertEqual(first, second)
        self.assertEqual(1, fetch.call_count)


class ZhiBo88StreamHttpTest(unittest.TestCase):
    """走真实 HTTP 路由（ThreadingHTTPServer + Handler）验证 /api/stream/{id}?src=all。

    单元测试只覆盖函数层；这里补的是「播放器真正打的那条路径」：路由参数解析、
    X-Cache 头、JSON 序列化后的 sources 形状。上游仍全部 mock，无网络依赖。
    """

    MATCH = "880803"

    def setUp(self):
        proxy._stream_all_cache.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), proxy.Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = "http://127.0.0.1:%d/api/stream/%s?src=all" % (
            self.server.server_port, self.MATCH,
        )

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        proxy._stream_all_cache.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()

    def _clear_stream_cache(self):
        for key in list(proxy.STREAM_CACHE):
            if key.endswith("-" + self.MATCH):
                proxy.STREAM_CACHE.pop(key, None)

    @staticmethod
    def _links():
        return [
            {"name": "线路A2", "url": "https://media.example/live/a2.m3u8"},
            {"name": "线路Q3", "url": "https://media.example/live/q3.m3u8"},
        ]

    def _get(self, url):
        with urllib.request.urlopen(url, timeout=10) as response:
            return response.status, response.headers.get("X-Cache"), json.loads(response.read())

    def test_second_open_is_served_from_cache_without_new_upstream_probes(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()) as links, \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
            first_status, first_cache, first = self._get(self.base)
            second_status, second_cache, second = self._get(self.base)

        self.assertEqual((200, "MISS"), (first_status, first_cache))
        self.assertEqual((200, "HIT"), (second_status, second_cache))
        self.assertEqual(["线路A2", "线路Q3"], [item["name"] for item in first["sources"]])
        self.assertEqual(first, second)
        self.assertEqual(1, links.call_count)
        self.assertEqual(2, probe.call_count)
        # 播放器拿到的是可中继的原始地址 + 来源名，字段没在路由层被改写
        self.assertEqual("https://media.example/live/a2.m3u8", first["sources"][0]["url"])
        self.assertEqual(_source_id(self._links()[0]), first["sources"][0]["source"])

    def test_fresh_retry_after_coalesce_window_reprobes_and_reports_miss(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()) as links, \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            self._get(self.base)
            proxy._stream_all_cache[self.MATCH]["ts"] -= proxy.STREAM_ALL_FRESH_COALESCE + 1
            status, cache, payload = self._get(self.base + "&fresh=1")

        self.assertEqual((200, "MISS"), (status, cache))
        self.assertEqual(2, len(payload["sources"]))
        self.assertEqual(2, links.call_count)

    def test_legacy_dynamic_id_is_rejected_without_resolving_an_index(self):
        legacy_url = self.base.replace("src=all", "src=" + _legacy_source_id(0))
        with mock.patch.object(proxy, "_88z_source_links") as source_links, \
                mock.patch.object(proxy, "_resolve_88zhibo_direct") as resolve:
            status, cache, payload = self._get(legacy_url)

        self.assertEqual((200, "MISS"), (status, cache))
        self.assertIsNone(payload["url"])
        self.assertEqual("线路标识已失效，请重新选择", payload["error"])
        self.assertNotIn("error_code", payload)
        source_links.assert_not_called()
        resolve.assert_not_called()

    def test_offline_stable_id_is_machine_readable_without_index_fallback(self):
        removed = {
            "name": "线路A2",
            "url": "https://media.example/live/removed.m3u8?token=old",
        }
        source_id = _source_id(removed)
        url = self.base.replace("src=all", "src=" + source_id)

        with mock.patch.object(
                proxy, "_88z_source_links", return_value=self._links()) as source_links, \
                mock.patch.object(proxy, "_resolve_88zhibo_direct") as resolve, \
                mock.patch.object(proxy, "_probe_88z_hls_playable") as probe:
            status, cache, payload = self._get(url)

        self.assertEqual((200, "MISS"), (status, cache))
        self.assertEqual({
            "url": None,
            "error": "该线路已下线",
            "error_code": "source_offline",
        }, payload)
        source_links.assert_called_once_with(self.MATCH, fresh=False)
        resolve.assert_not_called()
        probe.assert_not_called()

    def test_rate_limited_list_read_still_answers_with_playable_sources(self):
        with mock.patch.object(proxy, "_88z_source_links", return_value=self._links()), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            self._get(self.base)

        proxy._stream_all_cache[self.MATCH]["ts"] -= proxy.STREAM_ALL_FRESH_COALESCE + 1
        with mock.patch.object(proxy, "_88z_source_links", side_effect=ValueError("HTTP 429")), \
                mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True) as probe:
            status, cache, payload = self._get(self.base + "&fresh=1")

        self.assertEqual((200, "HIT"), (status, cache))
        self.assertTrue(payload["stale"])
        self.assertEqual(["线路A2", "线路Q3"], [item["name"] for item in payload["sources"]])
        self.assertFalse(probe.called)


class ZhiBo88StableSourceContractTest(unittest.TestCase):
    MATCH = "880910"

    def setUp(self):
        proxy._stream_all_cache.clear()
        proxy._stream_all_locks.clear()
        proxy._stream_complete_locks.clear()
        proxy._stream_complete_resume.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()

    def tearDown(self):
        proxy._stream_all_cache.clear()
        proxy._stream_all_locks.clear()
        proxy._stream_complete_locks.clear()
        proxy._stream_complete_resume.clear()
        proxy._88z_source_links_cache.clear()
        self._clear_stream_cache()

    def _clear_stream_cache(self):
        for key in list(proxy.STREAM_CACHE):
            if key.endswith("-" + self.MATCH):
                proxy.STREAM_CACHE.pop(key, None)

    @staticmethod
    def _links():
        return [
            {"name": "线路A2", "url": "https://media.example/live/a2.m3u8"},
            {"name": "线路Q3", "url": "https://media.example/live/q3.m3u8"},
        ]

    def test_stable_id_uses_normalized_name_and_link(self):
        item = {
            "name": "  线路A2  ",
            "url": "HTTPS://MEDIA.EXAMPLE/live/a2.m3u8?quality=hd&token=old#player",
        }
        equivalent = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?quality=hd&token=new",
        }
        different_name = dict(equivalent, name="线路A2备用")
        different_path = dict(equivalent, url="https://media.example/live/a2-alt.m3u8")

        source_id = proxy._88z_source_id(item)
        self.assertRegex(source_id, r"^88z_[0-9a-f]{16}$")
        self.assertEqual(source_id, proxy._88z_source_id(equivalent))
        self.assertNotEqual(source_id, proxy._88z_source_id(different_name))
        self.assertNotEqual(source_id, proxy._88z_source_id(different_path))

    def test_stable_id_ignores_every_volatile_query_parameter(self):
        volatile_keys = (
            "auth_key", "token", "wsSecret", "wsABSTime", "t", "_t", "rnd",
            "sign", "signature", "expires", "expire", "timestamp", "ts",
        )
        baseline = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?quality=hd",
        }
        expected = _source_id(baseline)

        for key in volatile_keys:
            for signed_key, signed_value in ((key, "old"), (key.upper(), "new")):
                with self.subTest(key=signed_key):
                    signed = dict(
                        baseline,
                        url="https://media.example/live/a2.m3u8?%s=%s&quality=hd"
                            % (signed_key, signed_value),
                    )
                    self.assertEqual(expected, _source_id(signed))

    def test_stable_id_unwraps_88player_and_keeps_sorted_stable_query(self):
        inner = (
            "https://media.example/live/a2.m3u8"
            "?quality=hd&channel=2&token=old#ignored")
        wrapped = (
            "https://play.88player.top/m3u8.html?url="
            + urllib.parse.quote(inner, safe=""))
        equivalent = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?channel=2&quality=hd",
        }
        different_query = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?channel=3&quality=hd",
        }

        source_id = _source_id({"name": "线路A2", "url": wrapped})
        self.assertEqual(source_id, _source_id(equivalent))
        self.assertNotEqual(source_id, _source_id(different_query))

    def test_stable_id_html_unescapes_before_normalizing(self):
        escaped = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?a=1&amp;b=2&amp;token=old",
        }
        plain = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?a=1&b=2",
        }
        self.assertEqual(_source_id(escaped), _source_id(plain))

    def test_source_wrapper_validates_absolute_and_relative_share_links(self):
        links = self._links()
        for share_link in (
                "/live/%s/source" % self.MATCH,
                "live/%s/source" % self.MATCH,
                "https://www.88kanqiu.cx/live/%s/source?from=mirror"
                % self.MATCH):
            with self.subTest(share_link=share_link):
                response = _source_response(links, share_link=share_link)
                self.assertEqual(
                    links,
                    proxy._decode_88zhibo_source_links(response, match_id=self.MATCH))

        for share_link in (
                "/live/880911/source",
                "https://www.88kanqiu.cx/live/880911/source",
                "/other/%s/live/880911/source" % self.MATCH,
                None):
            with self.subTest(share_link=share_link):
                response = _source_response(links, share_link=share_link)
                with self.assertRaisesRegex(ValueError, "不属于当前比赛"):
                    proxy._decode_88zhibo_source_links(response, match_id=self.MATCH)

        # 旧调用不传 match_id 时仍只解码，不做场次校验。
        self.assertEqual(
            links,
            proxy._decode_88zhibo_source_links(
                _source_response(links, share_link="/live/880911/source")))

    def test_source_links_rotates_mirror_after_wrong_match_payload(self):
        primary = "https://primary.example/"
        backup = "https://backup.example/"
        links = self._links()
        calls = []

        def fake_fetch(url, **kwargs):
            calls.append((url, kwargs.get("referer")))
            if url.startswith(primary):
                return _source_response(links, share_link="/live/880911/source")
            return _source_response(links, match_id=self.MATCH)

        with mock.patch.object(proxy, "SOURCE_MIRRORS", [primary, backup]), \
                mock.patch.dict(
                    proxy._active_source, {"i": 0, "url": primary}, clear=True), \
                mock.patch.object(proxy, "fetch_url", side_effect=fake_fetch):
            actual = proxy._88z_source_links(self.MATCH, fresh=True)
            active_source = dict(proxy._active_source)

        self.assertEqual(links, actual)
        self.assertEqual(
            [
                (primary + "live/%s/source" % self.MATCH, primary),
                (backup + "live/%s/source" % self.MATCH, backup),
            ],
            calls,
        )
        self.assertEqual(1, active_source["i"])
        self.assertEqual(backup, active_source["url"])

    def test_source_links_never_accepts_a_wrong_match_from_every_mirror(self):
        primary = "https://primary.example/"
        backup = "https://backup.example/"
        links = self._links()
        wrong_match = _source_response(links, share_link="/live/880911/source")

        with mock.patch.object(proxy, "SOURCE_MIRRORS", [primary, backup]), \
                mock.patch.dict(
                    proxy._active_source, {"i": 0, "url": primary}, clear=True), \
                mock.patch.object(proxy, "fetch_url", return_value=wrong_match) as fetch:
            with self.assertRaisesRegex(ValueError, "不属于当前比赛"):
                proxy._88z_source_links(self.MATCH, fresh=True)

        self.assertEqual(2, fetch.call_count)
        self.assertEqual({}, proxy._88z_source_links_cache)

    def test_dynamic_source_only_accepts_stable_ids(self):
        links = self._links()
        source_id = _source_id(links[1])

        with mock.patch.object(proxy, "_resolve_88zhibo_direct") as resolve:
            for legacy_id in (
                    _legacy_source_id(0), _legacy_source_id(1),
                    _legacy_source_id(1, width=4)):
                with self.subTest(legacy_id=legacy_id):
                    payload, cached = proxy.resolve_88zhibo_stream(
                        self.MATCH, legacy_id, source_links=links)
                    self.assertFalse(cached)
                    self.assertIsNone(payload["url"])
                    self.assertEqual("线路标识已失效，请重新选择", payload["error"])
            resolve.assert_not_called()

        with mock.patch.object(
                proxy, "_resolve_88zhibo_direct",
                return_value=("https://media.example/q3.m3u8", links[1]["url"], "线路Q3"),
        ) as resolve, mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, fresh=True, source_links=links)

        self.assertFalse(cached)
        self.assertEqual(source_id, payload["source"])
        self.assertEqual("线路Q3", payload["name"])
        resolve.assert_called_once_with(
            self.MATCH, source_id, source_links=links, fresh=True)

    def test_renewal_hits_the_same_route_after_reordering_and_signature_rotation(self):
        original = [
            {
                "name": "线路A2",
                "url": "https://media.example/live/a2.m3u8?token=old&quality=hd",
            },
            {
                "name": "线路Q3",
                "url": "https://media.example/live/q3.m3u8?token=old&quality=hd",
            },
        ]
        rotated = [
            {
                "name": "线路Q3",
                "url": "https://media.example/live/q3.m3u8?token=new&quality=hd",
            },
            {
                "name": "线路A2",
                "url": "https://media.example/live/a2.m3u8?token=new&quality=hd",
            },
        ]
        source_id = _source_id(original[0])
        self.assertEqual(source_id, _source_id(rotated[1]))

        with mock.patch.object(
                proxy, "_resolve_88zhibo_direct",
                return_value=("https://media.example/a2-new.m3u8", rotated[1]["url"], "线路A2"),
        ) as resolve, mock.patch.object(proxy, "_probe_88z_hls_playable", return_value=True):
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, fresh=True, source_links=rotated)

        self.assertFalse(cached)
        self.assertEqual("线路A2", payload["name"])
        self.assertEqual("https://media.example/a2-new.m3u8", payload["url"])
        resolve.assert_called_once_with(
            self.MATCH, source_id, source_links=rotated, fresh=True)

    def test_renewal_reports_offline_route_without_falling_back_to_an_index(self):
        removed = {
            "name": "线路A2",
            "url": "https://media.example/live/a2.m3u8?token=old",
        }
        current_links = [
            {
                "name": "线路Q3",
                "url": "https://media.example/live/q3.m3u8?token=new",
            },
            {
                "name": "线路C4",
                "url": "https://media.example/live/c4.m3u8?token=new",
            },
        ]
        source_id = _source_id(removed)
        cache_key = "%s-%s" % (source_id, self.MATCH)
        proxy.STREAM_CACHE[cache_key] = {
            "ts": time.time(),
            "verified_at": time.monotonic(),
            "link": removed["url"],
            "data": {"url": "https://media.example/stale-a2.m3u8"},
        }

        with mock.patch.object(proxy, "_resolve_88zhibo_direct") as resolve, \
                mock.patch.object(proxy, "_probe_88z_hls_playable") as probe:
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, source_links=current_links)

        self.assertFalse(cached)
        self.assertIsNone(payload["url"])
        self.assertEqual("该线路已下线", payload["error"])
        self.assertEqual("source_offline", payload["error_code"])
        self.assertNotIn(cache_key, proxy.STREAM_CACHE)
        resolve.assert_not_called()
        probe.assert_not_called()

    def test_temporary_failures_never_report_source_offline(self):
        links = self._links()
        source_id = _source_id(links[0])

        with mock.patch.object(
                proxy, "_88z_source_links", side_effect=TimeoutError("source list timeout")):
            payload, cached = proxy.resolve_88zhibo_stream(self.MATCH, source_id)
        self.assertFalse(cached)
        self.assertIsNone(payload["url"])
        self.assertIn("source list timeout", payload["error"])
        self.assertNotIn("error_code", payload)

        with mock.patch.object(
                proxy, "_resolve_88zhibo_direct",
                side_effect=proxy._AndroidDecryptBusy("线路解密繁忙")):
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, source_links=links)
        self.assertFalse(cached)
        self.assertIsNone(payload["url"])
        self.assertEqual("线路解密繁忙", payload["error"])
        self.assertNotIn("error_code", payload)

        with mock.patch.object(
                proxy, "_resolve_88zhibo_direct",
                side_effect=TimeoutError("resolver timeout")):
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, source_links=links)
        self.assertFalse(cached)
        self.assertIsNone(payload["url"])
        self.assertIn("resolver timeout", payload["error"])
        self.assertNotIn("error_code", payload)

        with mock.patch.object(
                proxy, "_resolve_88zhibo_direct",
                return_value=(
                    "https://media.example/a2.m3u8", links[0]["url"], "线路A2",
                )), mock.patch.object(
                    proxy, "_probe_88z_hls_playable", return_value=False):
            payload, cached = proxy.resolve_88zhibo_stream(
                self.MATCH, source_id, source_links=links)
        self.assertFalse(cached)
        self.assertIsNone(payload["url"])
        self.assertEqual("线路A2清单或媒体分片当前不可用", payload["error"])
        self.assertNotIn("error_code", payload)

    def test_src_all_keeps_ids_across_reordering_and_deduplicates_stable_ids(self):
        original = [
            {
                "name": "线路Q3",
                "url": "https://media.example/live/q3.m3u8?token=old&quality=hd",
            },
            {
                "name": "线路A2",
                "url": "https://media.example/live/a2.m3u8?token=old&quality=hd",
            },
        ]
        reordered_with_duplicate = [
            {
                "name": "线路A2",
                "url": "https://media.example/live/a2.m3u8?token=new&quality=hd",
            },
            {
                "name": "线路Q3",
                "url": "https://media.example/live/q3.m3u8?token=new&quality=hd",
            },
            {
                "name": "线路A2",
                "url": "https://media.example/live/a2.m3u8?quality=hd&token=newer",
            },
        ]
        expected_ids = [_source_id(original[1]), _source_id(original[0])]
        calls = []

        def resolve(_match_id, src, _fresh, _links):
            calls.append(src)
            return {"url": "https://media.example/%s.m3u8" % src}, False

        with mock.patch.object(
                proxy, "_88z_source_links", return_value=reordered_with_duplicate,
        ), mock.patch.object(proxy, "resolve_88zhibo_stream", side_effect=resolve):
            payload, cached = proxy.resolve_88zhibo_streams(self.MATCH, fresh=True)

        self.assertFalse(cached)
        self.assertCountEqual(expected_ids, calls)
        self.assertEqual(2, len(calls))
        self.assertEqual(
            expected_ids, [source["source"] for source in payload["sources"]])
        self.assertEqual(
            ["线路A2", "线路Q3"], [source["name"] for source in payload["sources"]])
        self.assertEqual(expected_ids[0], payload["source"])
        self.assertEqual(2, len(set(calls)))

    def test_fixed_sources_remain_compatible(self):
        links = [
            {"name": "线路A2", "url": "https://media.example/live/a2.m3u8"},
            {"name": "线路migu", "url": "https://media.example/live/migu.m3u8"},
            {"name": "线路Q2", "url": "https://media.example/live/q2.m3u8"},
            {"name": "线路Q3", "url": "https://media.example/live/q3.m3u8"},
            {"name": "线路C4", "url": "https://media.example/live/c4.m3u8"},
        ]

        for src in ("a2", "migu", "q2", "q3", "c4"):
            with self.subTest(src=src):
                expected_name = proxy._88Z_SOURCE_LABELS[src]
                with mock.patch.object(
                        proxy, "_resolve_88zhibo_link",
                        return_value=(
                            "https://media.example/%s.m3u8" % src,
                            "https://media.example/%s-player" % src,
                            expected_name,
                        ),
                ) as resolve_link, mock.patch.object(
                        proxy, "_probe_88z_hls_playable", return_value=True):
                    payload, cached = proxy.resolve_88zhibo_stream(
                        self.MATCH, src, fresh=True, source_links=links)

                self.assertFalse(cached)
                self.assertEqual(src, payload["source"])
                self.assertEqual(expected_name, payload["name"])
                resolve_link.assert_called_once_with(
                    links[("a2", "migu", "q2", "q3", "c4").index(src)],
                    expected_name,
                    match_id=self.MATCH,
                )


if __name__ == "__main__":
    unittest.main()
