from pathlib import Path
import tempfile
import unittest

import link_to_storage as lts


class TestLinkToStorage(unittest.TestCase):
    def test_is_http_url(self) -> None:
        self.assertTrue(lts.is_http_url("https://www.instagram.com/reel/DghY4GaNQPl/"))
        self.assertTrue(lts.is_http_url("http://example.com/v.mp4"))
        self.assertFalse(lts.is_http_url("ftp://example.com/v.mp4"))
        self.assertFalse(lts.is_http_url("not-a-url"))

    def test_encode_multipart(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            fp = Path(tmp) / "clip.mp4"
            fp.write_bytes(b"FAKEVIDEO")
            body, ctype = lts.encode_multipart(
                {"reqtype": "fileupload", "time": "24h"},
                "fileToUpload",
                fp,
            )
            self.assertTrue(ctype.startswith("multipart/form-data; boundary="))
            self.assertIn(b'name="reqtype"', body)
            self.assertIn(b"fileupload", body)
            self.assertIn(b'name="fileToUpload"; filename="clip.mp4"', body)
            self.assertIn(b"FAKEVIDEO", body)

    def test_parse_tmpfiles_url(self) -> None:
        raw = '{"status":"success","data":{"url":"https://tmpfiles.org/12345/clip.mp4"}}'
        self.assertEqual(
            lts.parse_tmpfiles_url(raw),
            "https://tmpfiles.org/dl/12345/clip.mp4",
        )
        with self.assertRaises(RuntimeError):
            lts.parse_tmpfiles_url('{"status":"error"}')

    def test_rejects_unknown_host(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            fp = Path(tmp) / "clip.mp4"
            fp.write_bytes(b"x")
            with self.assertRaises(ValueError):
                lts.upload_file(fp, host="unknown")


if __name__ == "__main__":
    unittest.main()
