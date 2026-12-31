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
        self.store = br.BurnStore(max_item_bytes=1024 * 1024, max_total_bytes=2 * 1024 * 1024)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), br.make_handler(self.store, 2, 60))
        self.port = self.server.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def _upload(self, data: bytes, max_views: int = 2, ttl: int = 60) -> dict:
        req = Request(
            f"{self.base}/upload",
            data=data,
            headers={
                "Content-Type": "video/mp4",
                "X-Filename": "clip.mp4",
                "X-Max-Views": str(max_views),
                "X-TTL-Seconds": str(ttl),
            },
            method="POST",
        )
        with urlopen(req) as resp:
            self.assertEqual(resp.status, 201)
            return json.loads(resp.read().decode("utf-8"))

    def test_two_view_limit_then_destroyed(self) -> None:
        meta = self._upload(b"HELLO_VIDEO_BYTES", max_views=2)
        view_url = self.base + meta["view_path"]

        # View 1 -> 200, 1 remaining
        with urlopen(view_url) as r1:
            self.assertEqual(r1.status, 200)
            self.assertEqual(r1.read(), b"HELLO_VIDEO_BYTES")
            self.assertEqual(r1.headers.get("X-Views-Remaining"), "1")

        # View 2 -> 200, 0 remaining (now wiped from RAM)
        with urlopen(view_url) as r2:
            self.assertEqual(r2.status, 200)
            self.assertEqual(r2.read(), b"HELLO_VIDEO_BYTES")
            self.assertEqual(r2.headers.get("X-Views-Remaining"), "0")

        # View 3 -> 410 Gone
        with self.assertRaises(HTTPError) as ctx:
            urlopen(view_url)
        self.assertEqual(ctx.exception.code, 410)
        self.assertEqual(self.store.active_count(), 0)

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
            headers={"Content-Type": "video/mp4"},
            method="POST",
        )
        try:
            urlopen(req)
            self.fail("Expected HTTP 413 for oversize upload")
        except HTTPError as exc:
            self.assertEqual(exc.code, 413)
        except OSError as exc:
            # On Linux/macOS, the server may send 413 + close the socket before the client
            # finishes writing the full oversize body, causing BrokenPipeError (32) or
            # ConnectionResetError (54/104), possibly wrapped inside urllib's URLError.
            errno = exc.errno
            if errno is None:
                errno = getattr(getattr(exc, "reason", None), "errno", None)
            self.assertIn(errno, (32, 54, 104))


if __name__ == "__main__":
    unittest.main()
