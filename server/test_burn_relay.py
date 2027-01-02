from http.server import ThreadingHTTPServer
import json
import threading
import time
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import burn_relay as br


class TestBurnRelay(unittest.TestCase):
    def setUp(self) -> None:
        self.admin_token = "test-admin-secret-token"
        self.store = br.BurnStore(max_item_bytes=1024 * 1024, max_total_bytes=2 * 1024 * 1024)
        self.pairing = br.PairingStore(max_devices=4)
        self.inbox = br.DirectInbox()
        self.server = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            br.make_handler(
                self.store,
                2,
                60,
                pairing=self.pairing,
                inbox=self.inbox,
                upload_token=self.admin_token,
            ),
        )
        self.port = self.server.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def _upload(
        self,
        data: bytes,
        max_views: int = 2,
        ttl: int = 60,
        ctype: str = "video/mp4",
        extra_headers: dict | None = None,
    ) -> dict:
        hdrs = {
            "Content-Type": ctype,
            "X-Filename": "clip.mp4",
            "X-Max-Views": str(max_views),
            "X-TTL-Seconds": str(ttl),
            "X-Upload-Token": self.admin_token,
        }
        if extra_headers:
            hdrs.update(extra_headers)
        req = Request(f"{self.base}/upload", data=data, headers=hdrs, method="POST")
        with urlopen(req) as resp:
            self.assertEqual(resp.status, 201)
            return json.loads(resp.read().decode("utf-8"))

    def _json_req(self, path: str, method: str = "GET", body: dict | None = None, headers: dict | None = None) -> tuple[int, dict]:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        hdrs = {"Content-Type": "application/json"}
        if headers:
            hdrs.update(headers)
        req = Request(f"{self.base}{path}", data=data, headers=hdrs, method=method)
        try:
            with urlopen(req) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except HTTPError as exc:
            return exc.code, json.loads(exc.read().decode("utf-8"))

    def test_two_view_limit_then_destroyed(self) -> None:
        meta = self._upload(b"HELLO_VIDEO_BYTES", max_views=2)
        view_url = self.base + meta["view_path"]

        with urlopen(view_url) as r1:
            self.assertEqual(r1.status, 200)
            self.assertEqual(r1.read(), b"HELLO_VIDEO_BYTES")
            self.assertEqual(r1.headers.get("X-Views-Remaining"), "1")
            self.assertEqual(r1.headers.get("X-Content-Type-Options"), "nosniff")
            self.assertIn("sandbox", r1.headers.get("Content-Security-Policy", ""))

        with urlopen(view_url) as r2:
            self.assertEqual(r2.status, 200)
            self.assertEqual(r2.read(), b"HELLO_VIDEO_BYTES")
            self.assertEqual(r2.headers.get("X-Views-Remaining"), "0")

        with self.assertRaises(HTTPError) as ctx:
            urlopen(view_url)
        self.assertEqual(ctx.exception.code, 410)
        self.assertEqual(self.store.active_count(), 0)

    def test_xss_html_forced_attachment(self) -> None:
        meta = self._upload(b"<script>alert(1)</script>", max_views=2, ctype="text/html")
        view_url = self.base + meta["view_path"]
        with urlopen(view_url) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers.get("Content-Type"), "application/octet-stream")
            self.assertIn("attachment", resp.headers.get("Content-Disposition", ""))
            self.assertEqual(resp.headers.get("X-Content-Type-Options"), "nosniff")
            self.assertEqual(resp.headers.get("Referrer-Policy"), "no-referrer")

    def test_manual_destroy_wipes_immediately(self) -> None:
        meta = self._upload(b"SECRET_CLIP", max_views=2)
        del_url = self.base + meta["delete_path"]
        view_url = self.base + meta["view_path"]

        req = Request(del_url, method="DELETE")
        with urlopen(req) as resp:
            self.assertEqual(resp.status, 200)

        with self.assertRaises(HTTPError) as ctx:
            urlopen(view_url)
        self.assertEqual(ctx.exception.code, 410)
        self.assertEqual(self.store.active_count(), 0)

    def test_ttl_expiration(self) -> None:
        token, _ = self.store.put(b"SHORT", "video/mp4", "s.mp4", max_views=2, ttl_seconds=0)
        time.sleep(0.05)
        self.assertIsNone(self.store.take_view(token))
        self.assertEqual(self.store.active_count(), 0)

    def test_rejects_oversize_upload(self) -> None:
        req = Request(
            f"{self.base}/upload",
            data=b"A" * (1024 * 1024 + 1),
            headers={"Content-Type": "video/mp4", "X-Upload-Token": self.admin_token},
            method="POST",
        )
        try:
            urlopen(req)
            self.fail("Expected HTTP 413 for oversize upload")
        except HTTPError as exc:
            self.assertEqual(exc.code, 413)
        except OSError as exc:
            errno = exc.errno
            if errno is None:
                errno = getattr(getattr(exc, "reason", None), "errno", None)
            self.assertIn(errno, (32, 54, 104))

    def test_tunnel_loopback_cannot_pair_or_read_without_token(self) -> None:
        # Even from 127.0.0.1 (as cloudflared forwards), unauthenticated requests MUST get 401.
        code, _ = self._json_req("/pair/otp", method="POST")
        self.assertEqual(code, 401)
        code, _ = self._json_req("/devices", method="GET")
        self.assertEqual(code, 401)
        code, _ = self._json_req("/inbox/poll", method="GET")
        self.assertEqual(code, 401)
        code, _ = self._json_req("/devices/deadbeef", method="DELETE")
        self.assertEqual(code, 401)

    def test_direct_share_respects_forwarded_https(self) -> None:
        self._upload(
            b"HTTPS_CLIP",
            extra_headers={"X-Direct-Share": "true", "X-Forwarded-Proto": "https"},
        )
        code, poll = self._json_req("/inbox/poll", headers={"X-Upload-Token": self.admin_token})
        self.assertEqual(code, 200)
        self.assertEqual(len(poll["items"]), 1)
        self.assertTrue(poll["items"][0]["view_url"].startswith("https://"))
        self.assertTrue(poll["items"][0]["delete_url"].startswith("https://"))

    def test_otp_pairing_four_device_limit_and_direct_share(self) -> None:
        admin_hdr = {"X-Upload-Token": self.admin_token}
        tokens = []
        ids = []
        for i in range(4):
            code, otp_resp = self._json_req("/pair/otp", method="POST", headers=admin_hdr)
            self.assertEqual(code, 200)
            otp = otp_resp["otp"]
            self.assertEqual(len(otp), 6)

            code, bind_resp = self._json_req(
                "/pair/bind",
                method="POST",
                body={"otp": otp, "device_name": f"Dev-{i}", "role": "app" if i == 0 else "ai"},
            )
            self.assertEqual(code, 200)
            self.assertEqual(bind_resp["connected_devices"], i + 1)
            self.assertEqual(bind_resp["max_devices"], 4)
            tokens.append(bind_resp["device_token"])
            ids.append(bind_resp["device_id"])

        code, _ = self._json_req("/pair/otp", method="POST", headers=admin_hdr)
        self.assertEqual(code, 409)

        code, dev_list = self._json_req("/devices", headers={"X-Device-Token": tokens[0]})
        self.assertEqual(code, 200)
        self.assertEqual(dev_list["connected_devices"], 4)
        for d in dev_list["devices"]:
            self.assertNotIn("device_token", d)
            self.assertNotIn("token", d)

        code, _ = self._json_req(
            "/inbox/push",
            method="POST",
            body={"view_url": "https://tmpfiles.org/dl/demo.mp4", "host": "tmpfiles", "filename": "demo.mp4"},
            headers={"X-Device-Token": tokens[0]},
        )
        self.assertEqual(code, 201)
        code, poll1 = self._json_req("/inbox/poll", headers={"X-Device-Token": tokens[1]})
        self.assertEqual(code, 200)
        self.assertEqual(len(poll1["items"]), 1)
        self.assertEqual(poll1["items"][0]["view_url"], "https://tmpfiles.org/dl/demo.mp4")
        code, poll2 = self._json_req("/inbox/poll", headers={"X-Device-Token": tokens[1]})
        self.assertEqual(code, 200)
        self.assertEqual(len(poll2["items"]), 0)

        code, _ = self._json_req(f"/devices/{ids[3]}", method="DELETE", headers={"X-Device-Token": tokens[0]})
        self.assertEqual(code, 200)
        self.assertEqual(self.pairing.count(), 3)

    def test_upload_token_enforced_when_configured(self) -> None:
        store = br.BurnStore(max_item_bytes=1024 * 1024, max_total_bytes=2 * 1024 * 1024)
        srv = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            br.make_handler(store, 2, 60, upload_token="topsecret123", require_pairing=True),
        )
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = f"http://127.0.0.1:{srv.server_address[1]}/upload"
            req_no = Request(url, data=b"HI", headers={"Content-Type": "video/mp4"}, method="POST")
            with self.assertRaises(HTTPError) as ctx:
                urlopen(req_no)
            self.assertEqual(ctx.exception.code, 401)
            req_ok = Request(
                url,
                data=b"HI",
                headers={"Content-Type": "video/mp4", "X-Upload-Token": "topsecret123"},
                method="POST",
            )
            with urlopen(req_ok) as resp:
                self.assertEqual(resp.status, 201)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_open_uploads_allows_upload_but_keeps_admin_protected(self) -> None:
        store = br.BurnStore(max_item_bytes=1024 * 1024, max_total_bytes=2 * 1024 * 1024)
        srv = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            br.make_handler(store, 2, 60, upload_token="admintok", open_uploads=True),
        )
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            base = f"http://127.0.0.1:{srv.server_address[1]}"
            # Upload without token succeeds when open_uploads=True
            req_up = Request(f"{base}/upload", data=b"OPEN", headers={"Content-Type": "video/mp4"}, method="POST")
            with urlopen(req_up) as resp:
                self.assertEqual(resp.status, 201)
            # Admin/pairing endpoints stay protected (401)
            for path, method in [("/pair/otp", "POST"), ("/devices", "GET"), ("/inbox/poll", "GET")]:
                req = Request(f"{base}{path}", method=method)
                with self.assertRaises(HTTPError) as ctx:
                    urlopen(req)
                self.assertEqual(ctx.exception.code, 401)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_store_reserve_prevents_over_budget(self) -> None:
        store = br.BurnStore(max_item_bytes=100, max_total_bytes=150)
        self.assertTrue(store.reserve(90))
        self.assertFalse(store.reserve(70))
        store.release(90)
        self.assertTrue(store.reserve(70))
        store.release(70)


if __name__ == "__main__":
    unittest.main()
