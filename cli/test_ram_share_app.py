import unittest

import ram_share_app as app


class TestRamShareApp(unittest.TestCase):
    def test_is_http_url(self) -> None:
        self.assertTrue(app.is_http_url("https://www.instagram.com/reel/DghY4GaNQPl/"))
        self.assertTrue(app.is_http_url("http://example.com/v.mp4"))
        self.assertFalse(app.is_http_url("file:///etc/passwd"))
        self.assertFalse(app.is_http_url("ftp://example.com/x"))

    def test_encode_multipart_bytes(self) -> None:
        body, ctype = app.encode_multipart_bytes(
            {"reqtype": "fileupload", "time": "1h"},
            "fileToUpload",
            "video.mp4",
            b"INRAMBYTES",
        )
        self.assertTrue(ctype.startswith("multipart/form-data; boundary="))
        self.assertIn(b'name="time"', body)
        self.assertIn(b"1h", body)
        self.assertIn(b'filename="video.mp4"', body)
        self.assertIn(b"INRAMBYTES", body)

    def test_parse_tmpfiles_url(self) -> None:
        raw = '{"status":"success","data":{"url":"https://tmpfiles.org/98765/video.mp4"}}'
        self.assertEqual(
            app.parse_tmpfiles_url(raw),
            "https://tmpfiles.org/dl/98765/video.mp4",
        )
        with self.assertRaises(RuntimeError):
            app.parse_tmpfiles_url('{"status":"fail"}')

    def test_upload_validation(self) -> None:
        with self.assertRaises(ValueError):
            app.upload_bytes(b"x", "video.mp4", host="badhost")
        with self.assertRaises(ValueError):
            app.upload_bytes(b"x", "video.mp4", host="litterbox", expire="99h")


if __name__ == "__main__":
    unittest.main()
