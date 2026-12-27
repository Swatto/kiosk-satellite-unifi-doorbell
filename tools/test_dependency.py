"""Pinned test-only org.json JAR. Android supplies org.json at runtime."""
import hashlib
from http.client import IncompleteRead
from pathlib import Path
import ssl
import stat
from tempfile import NamedTemporaryFile
import time
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, HTTPRedirectHandler

JSON_NAME = 'json-20250517.jar'
JSON_URL = 'https://repo.maven.apache.org/maven2/org/json/json/20250517/' + JSON_NAME
# SHA-256 computed from a fresh official HTTPS JAR, byte-identical to the
# previously verified cache and consistent with official Maven SHA-1
# d67181bbd819ccceb929b580a4e2fcb0c8b17cd8 (no SHA-256 sidecar available).
# If updating the pin, update CI's exact-digest cache key as well.
JSON_SIZE = 82710
JSON_SHA256 = '3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796'


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # Use only the exact HTTPS Maven Central artifact.


def matches(path):
    try:
        # Never follow a cached symlink or open a FIFO/device. The cache
        # directory is trusted not to be concurrently mutated by an adversary.
        if not stat.S_ISREG(path.lstat().st_mode):
            return False
        with path.open('rb') as stream:
            content = stream.read(JSON_SIZE + 1)
    except FileNotFoundError:
        return False
    return len(content) == JSON_SIZE and hashlib.sha256(content).hexdigest() == JSON_SHA256


def ensure_json_jar(directory, fetch=None, sleep=time.sleep):
    jar = directory / JSON_NAME
    if matches(jar):
        return jar  # A verified warm cache needs no network, not even a checksum request.
    if fetch is None:
        fetch = build_opener(NoRedirect()).open
    for delay in (2, 4, 8, None):
        try:
            with fetch(JSON_URL, timeout=30) as response:
                content = response.read(JSON_SIZE + 1)
            break
        except HTTPError as error:
            error.close()
            if delay is None or not (error.code == 429 or 500 <= error.code < 600):
                raise
        except (URLError, TimeoutError, ConnectionError, IncompleteRead) as error:
            if delay is None or isinstance(getattr(error, 'reason', error), ssl.SSLError):
                raise
        sleep(delay)
    # Verify a temporary sibling before atomically installing it. A failed
    # download or invalid checksum never replaces an existing cached jar.
    temporary = None
    try:
        with NamedTemporaryFile(dir=directory, prefix=JSON_NAME + '.', delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(content)
        if not matches(temporary):
            raise ValueError('Downloaded test-only org.json JAR does not match pinned SHA-256/size')
        temporary.replace(jar)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    return jar
