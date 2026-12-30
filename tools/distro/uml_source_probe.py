# SPDX-License-Identifier: GPL-3.0-or-later
"""Read only HTTP metadata from a reviewed source. No implicit redirects or downloads."""
from http.client import HTTPException, HTTPSConnection
import re
import socket
import ssl
import time
from urllib.parse import unquote, urljoin, urlsplit


def checked_url(url, hosts):
    # Match the entire authority. No userinfo, nonstandard ports, query,
    # fragments, path separators hidden by escaping or unreviewed mirrors.
    if not isinstance(url, str) or not re.fullmatch(
            r"https://[a-z0-9.-]+/(?:[a-zA-Z0-9/._+:-]|%3[Aa])+", url):
        raise ValueError("invalid_url")
    target = urlsplit(url)
    if target.netloc not in hosts or any(s in ("", ".", "..") for s in target.path[1:].split("/")):
        raise ValueError("outside_source")
    return target


def _header(response, name):
    values = response.headers.get_all(name, [])
    if len(values) > 1:
        raise ValueError("ambiguous_" + name.lower())
    return values[0] if values else None


def _inspect(response, method, expected_size, offset=None):
    if (_header(response, "Content-Encoding") or "identity").lower() != "identity":
        raise ValueError("encoded_response")
    length = _header(response, "Content-Length")
    span = _header(response, "Content-Range")
    transfer = _header(response, "Transfer-Encoding")
    if transfer is not None and (length is not None or transfer.lower() != "chunked"):
        raise ValueError("invalid_transfer_encoding")
    if length is not None and not re.fullmatch(r"[0-9]{1,18}", length):
        raise ValueError("invalid_length")
    if method == "GET" and response.status == 206:
        start = offset or 0
        if span != f"bytes {start}-{start}/{expected_size}" or length not in (None, "1"):
            raise ValueError("range_mismatch")
    elif response.status == 200 and span is None:
        if offset is not None:
            raise ValueError("range_ignored")
        if length is None and method == "HEAD":
            return False  # some mirrors omit Content-Length for HEAD
        if length is None or int(length) != expected_size:
            raise ValueError("length_mismatch")
    else:
        raise ValueError("unexpected_response")
    if method == "GET" and len(response.read(1)) != 1:
        raise ValueError("short_body")
    return True


def probe(url, hosts, size, *, offset=None, preserve_path=False, connect=HTTPSConnection, sleep=time.sleep):
    """Return a bounded trace. A positive response never certifies a hash."""
    method = "GET" if offset is not None else "HEAD"
    log = []
    seen = set()
    retries = redirects = 0
    result = dict(ok=False, sha256_verified=False, expected_bytes=size, requests=log)
    try:
        if offset is not None and (type(offset) is not int or not 0 < offset < size):
            raise ValueError("invalid_offset")
        source = checked_url(url, hosts)
        while True:
            target = checked_url(url, hosts)
            if target.path.rsplit("/", 1)[1] != source.path.rsplit("/", 1)[1]:
                raise ValueError("redirect_artifact_changed")
            # Different dated builds can all be named rootfs.squashfs.
            if preserve_path and unquote(target.path) != unquote(source.path):
                raise ValueError("redirect_path_changed")
            step = dict(method=method, host=target.netloc)
            log.append(step)
            delay = 1 << retries
            connection = connect(target.netloc, timeout=10)
            try:
                headers = {"Accept-Encoding": "identity", "User-Agent": "Orchestella-UML-QA/1"}
                if method == "GET":
                    start = offset or 0
                    headers["Range"] = f"bytes={start}-{start}"
                    step["range_start"] = start
                connection.request(method, target.path, headers=headers)
                with connection.getresponse() as response:
                    status = step["status"] = response.status
                    if status in (301, 302, 303, 307, 308):
                        location = _header(response, "Location")
                        if not location or re.search(r"[\x00-\x20\x7f\\?#]", location):
                            raise ValueError("invalid_location")
                        seen.add(url)
                        url = urljoin(url, location)
                        redirects += 1
                        if url in seen or redirects > 3:
                            raise ValueError("redirect_limit")
                        continue
                    if status in (200, 206):
                        step["length"] = _header(response, "Content-Length")
                        if _inspect(response, method, size, offset):
                            return dict(result, ok=True, observed_bytes=size, body_bytes_read=int(method == "GET"),
                                        range_verified=status == 206)
                        method = "GET"
                        continue
                    if status in (405, 501) and method == "HEAD":
                        method = "GET"
                        continue
                    if status not in (408, 429, 500, 502, 503, 504):
                        raise ValueError(f"http_{status}")
                    step["error"] = f"http_{status}"
                    retry_after = _header(response, "Retry-After")
                    if retry_after is not None:
                        if not re.fullmatch("[0-5]", retry_after):
                            raise ValueError("retry_deferred")
                        delay = max(delay, int(retry_after))
            except ssl.SSLCertVerificationError as error:
                # OpenSSL X509_V_ERR_CERT_NOT_YET_VALID / CERT_HAS_EXPIRED.
                codes = {9: "tls_certificate_future", 10: "tls_certificate_expired"}
                raise ValueError(codes.get(getattr(error, "verify_code", None), "tls_certificate")) from None
            except ssl.SSLEOFError:
                raise ValueError("tls_eof") from None
            except ssl.SSLError:
                raise ValueError("tls_error") from None
            except (OSError, HTTPException) as error:
                step["error"] = ("timeout" if isinstance(error, TimeoutError) else
                                 "dns_error" if isinstance(error, socket.gaierror) else "transport_error")
            finally:
                connection.close()
            if retries == 2:
                raise ValueError(step["error"])
            retries += 1
            step["retry_seconds"] = delay
            sleep(delay)
    except ValueError as error:
        return dict(result, error=str(error))
