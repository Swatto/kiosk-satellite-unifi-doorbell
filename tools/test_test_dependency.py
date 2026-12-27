"""Offline regression tests for the pinned test-only dependency."""
import hashlib
from http.client import IncompleteRead
import io
import os
from pathlib import Path
import ssl
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError, URLError

import test_dependency as dep

FIXTURE = b'synthetic test artifact'


class DownloadTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.jar = self.directory / dep.JSON_NAME
        self.calls, self.delays = [], []
        self.pin = patch.multiple(dep, JSON_SHA256=hashlib.sha256(FIXTURE).hexdigest(), JSON_SIZE=len(FIXTURE))
        self.pin.start()
        self.addCleanup(self.pin.stop)

    def download(self, *responses):
        remaining = iter(responses)

        def fetch(url, timeout):
            self.calls.append((url, timeout))
            self.assertEqual(dep.JSON_URL, url)
            self.assertEqual(30, timeout)
            response = next(remaining)
            if isinstance(response, Exception):
                raise response
            return io.BytesIO(response)

        return dep.ensure_json_jar(self.directory, fetch, self.delays.append)

    def http(self, code):
        return HTTPError(dep.JSON_URL, code, 'synthetic', {}, io.BytesIO())

    def test_verified_cache_never_connects(self):
        self.jar.write_bytes(FIXTURE)
        self.assertEqual(self.jar, self.download())
        self.assertEqual([], self.calls)

    def test_missing_and_corrupt_cache_replaced(self):
        self.assertEqual(self.jar, self.download(FIXTURE))
        self.assertEqual(FIXTURE, self.jar.read_bytes())
        self.jar.write_bytes(b'wrong')
        self.assertEqual(self.jar, self.download(FIXTURE))
        self.assertEqual(FIXTURE, self.jar.read_bytes())
        self.assertEqual([self.jar], list(self.directory.iterdir()))
        self.assertEqual(2, len(self.calls))

    def test_symlink_to_valid_or_corrupt_file_replaced_not_followed(self):
        target = self.directory / 'target.jar'
        for content in (FIXTURE, b'corrupt target'):
            with self.subTest(content=content):
                target.write_bytes(content)
                try:
                    self.jar.symlink_to(target)
                except (OSError, NotImplementedError):
                    self.skipTest('Symlinks not available on this platform')
                with patch.object(Path, 'open', side_effect=AssertionError('opened cache symlink')):
                    self.assertFalse(dep.matches(self.jar))
                self.assertEqual(self.jar, self.download(FIXTURE))
                self.assertFalse(self.jar.is_symlink())
                self.assertEqual(FIXTURE, self.jar.read_bytes())
                self.assertEqual(content, target.read_bytes())
                self.jar.unlink()
        self.assertEqual(2, len(self.calls))

    @unittest.skipUnless(hasattr(os, 'mkfifo'), 'FIFOs not available on this platform')
    def test_fifo_replaced_without_opening(self):
        try:
            os.mkfifo(self.jar)
        except (OSError, NotImplementedError):
            self.skipTest('FIFO creation unavailable')
        # A regression fails immediately rather than blocking on a FIFO read.
        with patch.object(Path, 'open', side_effect=AssertionError('opened cache FIFO')):
            self.assertFalse(dep.matches(self.jar))
        self.assertEqual(self.jar, self.download(FIXTURE))
        self.assertEqual(FIXTURE, self.jar.read_bytes())

    def test_directory_not_opened_or_removed(self):
        self.jar.mkdir()
        with patch.object(Path, 'open', side_effect=AssertionError('opened cache directory')):
            self.assertFalse(dep.matches(self.jar))
        with self.assertRaises(OSError):
            self.download(FIXTURE)
        self.assertTrue(self.jar.is_dir())
        self.assertEqual([self.jar], list(self.directory.iterdir()))

    def test_transient_errors_retry_with_bounded_delays(self):
        self.assertEqual(self.jar, self.download(self.http(429), self.http(503), URLError('temporary'), FIXTURE))
        self.assertEqual([2, 4, 8], self.delays)
        self.assertEqual(4, len(self.calls))
        self.assertEqual(FIXTURE, self.jar.read_bytes())

    def test_interrupted_download_retries(self):
        for error in (TimeoutError(), ConnectionResetError(), IncompleteRead(b'partial')):
            with self.subTest(error=error):
                self.assertEqual(self.jar, self.download(error, FIXTURE))
                self.jar.unlink()
        self.assertEqual([2, 2, 2], self.delays)
        self.assertEqual(6, len(self.calls))

    def test_retry_exhausted(self):
        with self.assertRaises(HTTPError):
            self.download(*(self.http(429) for _ in range(4)))
        self.assertEqual([2, 4, 8], self.delays)
        self.assertEqual(4, len(self.calls))
        self.assertFalse(self.jar.exists())

    def test_permanent_http_and_tls_fail_fast(self):
        for error in (self.http(404), self.http(302), URLError(ssl.SSLCertVerificationError('bad certificate'))):
            with self.subTest(error=error), self.assertRaises(URLError):
                self.download(error)
        self.assertEqual([], self.delays)
        self.assertEqual(3, len(self.calls))
        self.assertFalse(self.jar.exists())
        self.assertIsNone(dep.NoRedirect().redirect_request(None, None, 301, '', {}, 'http://example.invalid'))

    def test_bad_content_never_installed(self):
        for bad in (b'wrong size', b'x' * len(FIXTURE), b'x' * (len(FIXTURE) + 10)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                self.download(bad)
            self.assertFalse(self.jar.exists())
            self.assertEqual([], list(self.directory.iterdir()))
        self.jar.write_bytes(b'corrupt old cache')
        with self.assertRaises(ValueError):
            self.download(b'wrong')
        self.assertEqual(b'corrupt old cache', self.jar.read_bytes())
        self.assertEqual([self.jar], list(self.directory.iterdir()))
        self.assertEqual([], self.delays)


if __name__ == '__main__':
    unittest.main()
