#!/usr/bin/env python3
"""
Updates a Mudita Forum Community App listing (discourse-apk-ranking plugin) with a new
APK version, download URL, and SHA-256 checksum, then appends release notes to the
auto-generated audit comment on the topic.

Stdlib-only Python 3. Designed to run both in GitHub Actions (`.github/workflows/release.yml`)
and locally from the command line.

Authentication (either env var or CLI flag):
  - MUDITA_FORUM_COOKIE        Discourse `_t` session cookie (raw value or `_t=...`).
                               Automatically fetches a CSRF token from `/session/csrf.json`.
                               Works for both `/sideloaded-apps/reviews/<topic_id>` and `/posts`.
  - MUDITA_FORUM_USER_API_KEY  Discourse User API Key (`User-Api-Key` header). Note: Discourse
                               scopes may reject custom plugin routes with 403; use the `_t`
                               session cookie if `/sideloaded-apps/*` returns 403.

Examples:
  # Dry run against the live Still topic (no auth required):
  python3 tools/update-forum-release.py \\
    --topic-id 16492 --version 0.2.8 \\
    --apk-url https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk \\
    --apk-file dist/still-0.2.8.apk --notes-file notes.md --dry-run

  # Pull URL, checksum, and notes directly from a published GitHub Release:
  MUDITA_FORUM_COOKIE="..." python3 tools/update-forum-release.py \\
    --topic-id 16492 --from-gh-release v0.2.8
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

FORUM_BASE = "https://forum.mudita.com"
USER_AGENT = "Still-ForumUpdater/1.0 (+https://github.com/kongeskog/still)"
HTTP_TIMEOUT = 30
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
AUDIT_START = "<!-- apk-audit-start -->"
AUDIT_END = "<!-- apk-audit-end -->"
DEFAULT_CONFIG_DIR = Path.home() / ".config" / "mudita-forum"


class ForumError(RuntimeError):
    """Raised when a Mudita Forum API call fails."""

    def __init__(self, message: str, status: int | None = None, body: str = "") -> None:
        super().__init__(message)
        self.status = status
        self.body = body


def normalize_checksum(raw: str) -> str:
    s = raw.strip().lower()
    if s.startswith("sha256:"):
        s = s[len("sha256:") :]
    if not HEX64_RE.match(s):
        raise ValueError(f"Expected 64-character hex SHA-256 checksum, got: {raw!r}")
    return s


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def format_cookie_header(raw_cookie: str) -> str:
    val = raw_cookie.strip()
    if not val:
        return ""
    if "=" in val:
        return val
    return f"_t={val}"


def build_review_update_payload(
    current: dict[str, Any],
    *,
    version: str,
    apk_url: str,
    checksum: str,
) -> dict[str, Any]:
    """Builds the `{review: ...}` body matching discourse-apk-ranking's `saveEdit()`."""
    screenshots = current.get("screenshot_urls") or []
    if not isinstance(screenshots, list):
        screenshots = []

    review: dict[str, Any] = {
        "apk_version": version.strip(),
        "apk_link": apk_url.strip(),
        "app_description": (current.get("app_description") or "").strip(),
        "known_issues": (current.get("known_issues") or "").strip(),
        "apk_checksum": normalize_checksum(checksum),
        "screenshot_urls": [str(u).strip() for u in screenshots if str(u).strip()],
        "icon_url": (current.get("icon_url") or "").strip(),
        "mmd_dedicated": bool(current.get("mmd_dedicated", False)),
    }
    if not current.get("author_is_developer", False):
        rating = current.get("author_rating")
        if rating is not None:
            review["author_rating"] = rating
    return {"review": review}


def review_matches(
    current: dict[str, Any],
    *,
    version: str,
    apk_url: str,
    checksum: str,
) -> bool:
    cur_ver = (current.get("apk_version") or "").strip()
    cur_url = (current.get("apk_link") or "").strip()
    cur_sha = (current.get("apk_checksum") or "").strip().lower()
    return (
        cur_ver == version.strip()
        and cur_url == apk_url.strip()
        and cur_sha == normalize_checksum(checksum)
    )


def merge_audit_post_with_notes(raw_audit: str, notes: str, *, force: bool = False) -> str | None:
    """
    Appends `notes` below `<!-- apk-audit-end -->` in an auto-generated audit comment.
    Returns `None` if notes are blank or the audit post already has release notes (unless `force`).
    """
    clean_notes = notes.strip()
    if not clean_notes:
        return None
    end_idx = raw_audit.find(AUDIT_END)
    if end_idx == -1:
        if clean_notes in raw_audit and not force:
            return None
        return f"{raw_audit.rstrip()}\n\n{clean_notes}"

    prefix = raw_audit[: end_idx + len(AUDIT_END)].rstrip()
    existing_after = raw_audit[end_idx + len(AUDIT_END) :].strip()
    if existing_after and not force:
        return None
    return f"{prefix}\n\n{clean_notes}"


def is_matching_audit_post(
    raw: str,
    *,
    version: str,
    checksum: str = "",
    expected_username: str | None = None,
    post_username: str | None = None,
) -> bool:
    if expected_username and post_username and post_username.lower() != expected_username.lower():
        return False
    if AUDIT_START not in raw or AUDIT_END not in raw:
        return False
    v = version.strip()
    c = checksum.strip().lower()
    return (bool(v) and (f"`{v}`" in raw or v in raw)) or (bool(c) and c in raw.lower())


class ForumClient:
    """Minimal stdlib HTTP client for Discourse + Mudita's discourse-apk-ranking plugin."""

    def __init__(
        self,
        base_url: str = FORUM_BASE,
        *,
        cookie: str = "",
        user_api_key: str = "",
        timeout: int = HTTP_TIMEOUT,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.cookie = format_cookie_header(cookie)
        self.user_api_key = user_api_key.strip()
        self.timeout = timeout
        self._csrf_token: str | None = None

    @property
    def is_authenticated(self) -> bool:
        return bool(self.cookie or self.user_api_key)

    def _headers(self, *, write: bool = False) -> dict[str, str]:
        headers = {
            "User-Agent": USER_AGENT,
            "Accept": "application/json",
            "X-Requested-With": "XMLHttpRequest",
        }
        if self.cookie:
            headers["Cookie"] = self.cookie
            if write:
                headers["X-CSRF-Token"] = self.ensure_csrf_token()
        elif self.user_api_key:
            headers["User-Api-Key"] = self.user_api_key
        return headers

    def request_raw(
        self,
        method: str,
        path: str,
        *,
        json_body: dict[str, Any] | None = None,
        write: bool = False,
        accept: str | None = None,
    ) -> bytes:
        url = path if path.startswith("http") else f"{self.base_url}{path}"
        headers = self._headers(write=write)
        if accept:
            headers["Accept"] = accept
        data: bytes | None = None
        if json_body is not None:
            data = json.dumps(json_body).encode("utf-8")
            headers["Content-Type"] = "application/json"

        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.read()
        except urllib.error.HTTPError as e:
            err_body = ""
            try:
                err_body = e.read().decode("utf-8", errors="replace")[:500]
            except Exception:
                pass
            hint = ""
            if e.code == 403 and self.user_api_key and not self.cookie and "/sideloaded-apps/" in path:
                hint = (
                    " (Discourse User-Api-Key scopes typically exclude custom plugin routes; "
                    "use MUDITA_FORUM_COOKIE with your `_t` session cookie instead.)"
                )
            elif e.code in (401, 403) and self.cookie:
                hint = " (Your `_t` session cookie may have expired; grab a fresh `_t` cookie from forum.mudita.com.)"
            raise ForumError(
                f"{method} {path} failed with HTTP {e.code}{hint}: {err_body}",
                status=e.code,
                body=err_body,
            ) from e
        except urllib.error.URLError as e:
            raise ForumError(f"{method} {path} network error: {e.reason}") from e

    def request_json(
        self,
        method: str,
        path: str,
        *,
        json_body: dict[str, Any] | None = None,
        write: bool = False,
    ) -> dict[str, Any]:
        raw = self.request_raw(method, path, json_body=json_body, write=write)
        if not raw:
            return {}
        return json.loads(raw.decode("utf-8"))

    def ensure_csrf_token(self) -> str:
        if self._csrf_token:
            return self._csrf_token
        resp = self.request_json("GET", "/session/csrf.json", write=False)
        token = resp.get("csrf")
        if not token or not isinstance(token, str):
            raise ForumError("Could not obtain CSRF token from /session/csrf.json")
        self._csrf_token = token
        return token

    def get_review(self, topic_id: int) -> dict[str, Any]:
        data = self.request_json("GET", f"/sideloaded-apps/reviews/{topic_id}.json")
        review = data.get("review")
        if not isinstance(review, dict):
            raise ForumError(f"Topic {topic_id} does not have an apk_review payload")
        return review

    def get_topic_stream(self, topic_id: int) -> list[int]:
        bust = int(time.time() * 1000)
        data = self.request_json("GET", f"/t/{topic_id}.json?_={bust}")
        stream = data.get("post_stream", {}).get("stream", [])
        return [int(pid) for pid in stream]

    def get_posts(self, topic_id: int, post_ids: list[int]) -> list[dict[str, Any]]:
        if not post_ids:
            return []
        query = "&".join(f"post_ids[]={pid}" for pid in post_ids)
        data = self.request_json("GET", f"/t/{topic_id}/posts.json?{query}")
        return list(data.get("post_stream", {}).get("posts", []))

    def get_post_raw(self, post_id: int) -> str:
        """Returns the editable `raw` markdown from `/posts/<id>.json` (excludes plugin audit prefix)."""
        data = self.request_json("GET", f"/posts/{post_id}.json")
        raw = data.get("raw")
        if isinstance(raw, str):
            return raw
        raise ForumError(f"Post {post_id} JSON did not include raw markdown")

    def get_raw_with_prefix(self, topic_id: int, post_number: int) -> str:
        """Returns the full raw markdown from `/raw/<topic_id>/<post_number>` (includes `<!-- apk-audit-start -->`)."""
        raw = self.request_raw(
            "GET",
            f"/raw/{topic_id}/{post_number}",
            accept="text/plain, */*",
        )
        return raw.decode("utf-8", errors="replace")

    def validate_link(self, url: str) -> dict[str, Any]:
        return self.request_json(
            "POST",
            "/sideloaded-apps/validate-link",
            json_body={"url": url},
            write=True,
        )

    def compute_checksum(self, url: str, user_checksum: str) -> dict[str, Any]:
        return self.request_json(
            "POST",
            "/sideloaded-apps/compute-checksum",
            json_body={"url": url, "user_checksum": user_checksum},
            write=True,
        )

    def update_review(self, topic_id: int, payload: dict[str, Any]) -> dict[str, Any]:
        return self.request_json(
            "PUT",
            f"/sideloaded-apps/reviews/{topic_id}",
            json_body=payload,
            write=True,
        )

    def verify_now(self, topic_id: int) -> dict[str, Any]:
        return self.request_json(
            "POST",
            "/sideloaded-apps/verify-now",
            json_body={"topic_id": topic_id},
            write=True,
        )

    def update_post(self, post_id: int, raw: str, edit_reason: str) -> dict[str, Any]:
        return self.request_json(
            "PUT",
            f"/posts/{post_id}.json",
            json_body={"post": {"raw": raw, "edit_reason": edit_reason}},
            write=True,
        )

    def create_post(self, topic_id: int, raw: str) -> dict[str, Any]:
        return self.request_json(
            "POST",
            "/posts.json",
            json_body={"topic_id": topic_id, "raw": raw},
            write=True,
        )

    def get_current_session(self) -> dict[str, Any]:
        return self.request_json("GET", "/session/current.json", write=False)


def read_secret_file(path: Path) -> str:
    try:
        if path.is_file():
            return path.read_text(encoding="utf-8").strip()
    except OSError:
        pass
    return ""


def write_secret_file(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(path.parent, 0o700)
    path.write_text(content.strip() + "\n", encoding="utf-8")
    os.chmod(path, 0o600)


def start_user_api_key_flow(
    forum_base: str,
    config_dir: Path,
    *,
    app_name: str = "Mudita Forum Release Updater",
    scopes: str = "read,write",
) -> str:
    """Generates a temporary RSA-2048 keypair, saves it to `pending-key.json`, and returns the auth URL."""
    with tempfile.TemporaryDirectory() as td:
        priv_path = Path(td) / "priv.pem"
        pub_path = Path(td) / "pub.pem"
        subprocess.run(
            ["openssl", "genrsa", "-out", str(priv_path), "2048"],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        subprocess.run(
            ["openssl", "rsa", "-in", str(priv_path), "-pubout", "-out", str(pub_path)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        priv_pem = priv_path.read_text(encoding="utf-8")
        pub_pem = pub_path.read_text(encoding="utf-8")

    nonce = secrets.token_hex(16)
    client_id = secrets.token_hex(16)
    pending_path = config_dir / "pending-key.json"
    write_secret_file(
        pending_path,
        json.dumps({"private_key_pem": priv_pem, "nonce": nonce, "client_id": client_id}),
    )

    params = urllib.parse.urlencode(
        {
            "application_name": app_name,
            "client_id": client_id,
            "scopes": scopes,
            "nonce": nonce,
            "public_key": pub_pem,
        }
    )
    return f"{forum_base.rstrip('/')}/user-api-key/new?{params}"


def decrypt_user_api_key_payload(private_key_pem: str, payload_b64: str, expected_nonce: str) -> str:
    """Decrypts Discourse's RSA-PKCS1-encrypted base64 User API Key payload and validates the nonce."""
    cleaned = "".join(payload_b64.split())
    try:
        ciphertext = base64.b64decode(cleaned, validate=True)
    except Exception as e:
        raise ForumError(f"Invalid base64 payload: {e}") from e

    with tempfile.TemporaryDirectory() as td:
        priv_path = Path(td) / "priv.pem"
        ct_path = Path(td) / "payload.bin"
        priv_path.write_text(private_key_pem, encoding="utf-8")
        os.chmod(priv_path, 0o600)
        ct_path.write_bytes(ciphertext)
        proc = subprocess.run(
            [
                "openssl",
                "pkeyutl",
                "-decrypt",
                "-inkey",
                str(priv_path),
                "-pkeyopt",
                "rsa_padding_mode:pkcs1",
                "-in",
                str(ct_path),
            ],
            capture_output=True,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise ForumError(f"Could not decrypt Discourse payload: {err}")
        plaintext = proc.stdout.decode("utf-8")

    try:
        data = json.loads(plaintext)
    except json.JSONDecodeError as e:
        raise ForumError(f"Decrypted payload is not valid JSON: {e}") from e

    if data.get("nonce") != expected_nonce:
        raise ForumError("Nonce mismatch in decrypted Discourse payload")
    key = data.get("key")
    if not isinstance(key, str) or not key.strip():
        raise ForumError("Decrypted Discourse payload missing `key`")
    return key.strip()


def finish_user_api_key_flow(config_dir: Path, payload_b64: str) -> Path:
    pending_path = config_dir / "pending-key.json"
    if not pending_path.is_file():
        raise ForumError(f"No pending keypair found at {pending_path}; run --mint-user-api-key first.")
    pending = json.loads(pending_path.read_text(encoding="utf-8"))
    key = decrypt_user_api_key_payload(
        pending["private_key_pem"],
        payload_b64,
        pending["nonce"],
    )
    key_path = config_dir / "user-api-key"
    write_secret_file(key_path, key)
    pending_path.unlink(missing_ok=True)
    return key_path


def check_auth(client: ForumClient, *, test_apk_url: str) -> dict[str, Any]:
    """Verifies Discourse identity and tests whether mudita's sideloaded-apps plugin accepts this auth."""
    if not client.is_authenticated:
        raise ForumError("No credentials configured (env var, CLI flag, or ~/.config/mudita-forum/).")
    auth_kind = "cookie" if client.cookie else "user-api-key"
    session = client.get_current_session()
    user = (session.get("current_user") or {}).get("username")
    out: dict[str, Any] = {
        "auth_kind": auth_kind,
        "username": user,
        "session_ok": bool(user),
        "plugin_validate_link_ok": False,
        "plugin_status": None,
        "plugin_detail": None,
    }
    try:
        resp = client.validate_link(test_apk_url)
        out["plugin_validate_link_ok"] = bool(resp.get("valid", False))
        out["plugin_status"] = 200
        out["plugin_detail"] = resp
    except ForumError as e:
        out["plugin_status"] = e.status
        out["plugin_detail"] = str(e)
    return out


def find_audit_post(
    client: ForumClient,
    *,
    topic_id: int,
    version: str,
    checksum: str = "",
    expected_username: str | None,
    min_post_id: int = 0,
    attempts: int = 5,
    delay_secs: float = 1.5,
) -> tuple[int, str, str] | None:
    """
    Locates the newest audit comment matching `version` or `checksum` (and optionally `id > min_post_id`).
    Returns `(post_id, full_raw_with_prefix, editable_raw)`.
    """
    for attempt in range(attempts):
        stream = client.get_topic_stream(topic_id)
        candidates = [pid for pid in stream[-10:] if pid > min_post_id] if min_post_id > 0 else stream[-10:]
        if candidates:
            posts = client.get_posts(topic_id, candidates)
            for post in reversed(posts):
                pid = int(post["id"])
                pnum = post.get("post_number")
                uname = post.get("username")
                if expected_username and uname and uname.lower() != expected_username.lower():
                    continue
                if pnum is not None:
                    full_raw = client.get_raw_with_prefix(topic_id, int(pnum))
                else:
                    full_raw = client.get_post_raw(pid)
                if is_matching_audit_post(
                    full_raw,
                    version=version,
                    checksum=checksum,
                    expected_username=expected_username,
                    post_username=uname,
                ):
                    editable_raw = client.get_post_raw(pid)
                    return pid, full_raw, editable_raw
        if attempt + 1 < attempts and delay_secs > 0:
            time.sleep(delay_secs)
    return None


def update_forum_release(
    client: ForumClient,
    *,
    topic_id: int,
    version: str,
    apk_url: str,
    checksum: str,
    notes: str = "",
    dry_run: bool = False,
    skip_validation: bool = False,
    force_notes: bool = False,
    post_fallback: bool = True,
    poll_attempts: int = 5,
    poll_delay_secs: float = 1.5,
) -> dict[str, Any]:
    """End-to-end Mudita Forum listing update + release notes comment update."""
    norm_checksum = normalize_checksum(checksum)
    current = client.get_review(topic_id)
    author_username = current.get("username")
    already_current = review_matches(
        current,
        version=version,
        apk_url=apk_url,
        checksum=norm_checksum,
    )
    payload = build_review_update_payload(
        current,
        version=version,
        apk_url=apk_url,
        checksum=norm_checksum,
    )

    result: dict[str, Any] = {
        "topic_id": topic_id,
        "previous_version": current.get("apk_version"),
        "version": version,
        "apk_url": apk_url,
        "checksum": norm_checksum,
        "review_updated": False,
        "comment_updated": False,
        "comment_post_id": None,
        "dry_run": dry_run,
    }

    if dry_run:
        result["already_current"] = already_current
        result["review_payload"] = payload
        result["notes_preview"] = notes.strip()
        return result

    if not client.is_authenticated:
        raise ForumError(
            "Authentication required: set MUDITA_FORUM_COOKIE (or MUDITA_FORUM_USER_API_KEY)."
        )

    prev_last_post_id = 0
    if not already_current:
        stream_before = client.get_topic_stream(topic_id)
        prev_last_post_id = stream_before[-1] if stream_before else 0

        if not skip_validation:
            link_check = client.validate_link(apk_url)
            if not link_check.get("valid", False):
                reason = link_check.get("reason") or "link validation failed"
                raise ForumError(f"Mudita Forum rejected APK URL: {reason}")
            if link_check.get("is_direct_download", True):
                cs_check = client.compute_checksum(apk_url, norm_checksum)
                if not cs_check.get("valid_download", False):
                    reason = cs_check.get("reason") or "APK URL is not a valid download"
                    raise ForumError(f"Mudita Forum checksum check failed: {reason}")
                if cs_check.get("user_checksum_match") is False:
                    raise ForumError(
                        f"Mudita Forum computed checksum {cs_check.get('checksum')} "
                        f"which does not match {norm_checksum}"
                    )
                if cs_check.get("checksum"):
                    payload["review"]["apk_checksum"] = normalize_checksum(str(cs_check["checksum"]))

        client.update_review(topic_id, payload)
        result["review_updated"] = True
        try:
            ver = client.verify_now(topic_id)
            if isinstance(ver.get("verification"), dict):
                result["verification"] = ver["verification"]
        except ForumError:
            pass

    clean_notes = notes.strip()
    version_changed = (current.get("apk_version") or "").strip() != version.strip()
    if clean_notes:
        # On a checksum-only refresh of an already-published version, skip re-posting duplicate
        # release notes if an earlier audit comment for this version already carries notes.
        if not version_changed and not force_notes:
            stream_now = client.get_topic_stream(topic_id)
            earlier = [pid for pid in stream_now[-10:] if not prev_last_post_id or pid <= prev_last_post_id]
            for post in reversed(client.get_posts(topic_id, earlier)):
                pid = int(post["id"])
                pnum = post.get("post_number")
                uname = post.get("username")
                if author_username and uname and uname.lower() != author_username.lower():
                    continue
                full_raw = (
                    client.get_raw_with_prefix(topic_id, int(pnum))
                    if pnum is not None
                    else client.get_post_raw(pid)
                )
                if is_matching_audit_post(
                    full_raw,
                    version=version,
                    checksum="",
                    expected_username=author_username,
                    post_username=uname,
                ):
                    if client.get_post_raw(pid).strip():
                        result["comment_post_id"] = pid
                        return result

        audit = find_audit_post(
            client,
            topic_id=topic_id,
            version=version,
            checksum=payload["review"]["apk_checksum"],
            expected_username=author_username,
            min_post_id=prev_last_post_id if result["review_updated"] else 0,
            attempts=poll_attempts,
            delay_secs=poll_delay_secs,
        )
        if audit is not None:
            post_id, full_raw, editable_raw = audit
            # Mudita's discourse-apk-ranking plugin strips `<!-- apk-audit-start -->...<!-- apk-audit-end -->`
            # from `/posts/<id>.json`'s editable `raw` and automatically preserves it on PUT.
            # When editable_raw does not contain the audit markers, send just the release notes;
            # otherwise preserve the prefix explicitly.
            if AUDIT_END not in editable_raw:
                if not editable_raw.strip() or force_notes:
                    merged: str | None = clean_notes
                else:
                    merged = None
            else:
                merged = merge_audit_post_with_notes(full_raw, clean_notes, force=force_notes)
            if merged is not None:
                client.update_post(post_id, merged, edit_reason=f"Add release notes for v{version}")
                result["comment_updated"] = True
            result["comment_post_id"] = post_id
        elif post_fallback:
            created = client.create_post(topic_id, clean_notes)
            result["comment_updated"] = True
            result["comment_post_id"] = created.get("id")

    return result


def load_from_gh_release(tag: str, repo: str | None = None) -> tuple[str, str, str, str]:
    """Reads `(version, apk_url, checksum, notes)` from a published GitHub Release via `gh`."""
    cmd = ["gh", "release", "view", tag, "--json", "tagName,body,assets"]
    if repo:
        cmd.extend(["--repo", repo])
    proc = subprocess.run(cmd, check=True, capture_output=True, text=True)
    data = json.loads(proc.stdout)
    tag_name = str(data.get("tagName") or tag).strip()
    version = tag_name.lstrip("v")
    body = str(data.get("body") or "").strip()
    assets = data.get("assets") or []
    apk_asset = next((a for a in assets if str(a.get("name", "")).lower().endswith(".apk")), None)
    if not apk_asset:
        raise ForumError(f"GitHub Release {tag_name} has no .apk asset")
    apk_url = str(apk_asset.get("url") or "").strip()
    digest = str(apk_asset.get("digest") or "").strip()
    checksum = normalize_checksum(digest) if digest else ""
    return version, apk_url, checksum, body


def parse_args(argv: list[str]) -> argparse.Namespace:
    p = argparse.ArgumentParser(
        description="Update a Mudita Forum Community App review and append release notes."
    )
    p.add_argument(
        "--forum-base",
        default=os.environ.get("MUDITA_FORUM_BASE", FORUM_BASE),
        help=f"Discourse base URL (default: {FORUM_BASE})",
    )
    p.add_argument(
        "--topic-id",
        type=int,
        default=int(os.environ["MUDITA_FORUM_TOPIC_ID"])
        if os.environ.get("MUDITA_FORUM_TOPIC_ID")
        else None,
        help="Mudita Forum topic ID (or set MUDITA_FORUM_TOPIC_ID)",
    )
    p.add_argument(
        "--from-gh-release",
        metavar="TAG",
        help="Populate version, APK URL, checksum, and notes from a GitHub Release tag (via gh CLI)",
    )
    p.add_argument("--gh-repo", help="Optional owner/repo for --from-gh-release")
    p.add_argument("--version", help="App version string (e.g. 0.2.8)")
    p.add_argument("--apk-url", help="Direct download URL to the release APK")
    p.add_argument("--checksum", help="64-char hex SHA-256 checksum (optional if --apk-file is given)")
    p.add_argument("--apk-file", type=Path, help="Local APK path to compute SHA-256 checksum from")
    p.add_argument("--notes", help="Markdown release notes to append to the update comment")
    p.add_argument("--notes-file", type=Path, help="File containing markdown release notes")
    p.add_argument(
        "--config-dir",
        type=Path,
        default=Path(os.environ.get("MUDITA_FORUM_CONFIG_DIR", str(DEFAULT_CONFIG_DIR))),
        help=f"Directory for local auth files (default: {DEFAULT_CONFIG_DIR})",
    )
    p.add_argument(
        "--cookie",
        default=os.environ.get("MUDITA_FORUM_COOKIE", ""),
        help="Discourse `_t` session cookie (or MUDITA_FORUM_COOKIE / <config-dir>/cookie)",
    )
    p.add_argument(
        "--user-api-key",
        default=os.environ.get("MUDITA_FORUM_USER_API_KEY", ""),
        help="Discourse User API Key (or MUDITA_FORUM_USER_API_KEY / <config-dir>/user-api-key)",
    )
    p.add_argument(
        "--mint-user-api-key",
        action="store_true",
        help="Generate a temporary RSA keypair and print a Discourse /user-api-key/new authorization URL",
    )
    p.add_argument(
        "--finish-user-api-key",
        metavar="BASE64_PAYLOAD",
        help="Decrypt the base64 payload copied from Discourse, save the key, and test plugin support",
    )
    p.add_argument(
        "--check-auth",
        action="store_true",
        help="Verify configured credentials against /session/current.json and /sideloaded-apps/validate-link",
    )
    p.add_argument("--dry-run", action="store_true", help="Inspect live review and print payload without writing")
    p.add_argument("--skip-validation", action="store_true", help="Skip /validate-link and /compute-checksum calls")
    p.add_argument("--force-notes", action="store_true", help="Overwrite existing text below the audit block")
    p.add_argument("--no-post-fallback", action="store_true", help="Do not create a standalone reply if no audit post is found")
    return p.parse_args(argv)


def resolve_credentials(args: argparse.Namespace) -> tuple[str, str]:
    cookie = args.cookie or read_secret_file(args.config_dir / "cookie")
    user_api_key = args.user_api_key or read_secret_file(args.config_dir / "user-api-key")
    return cookie, user_api_key


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)

    if args.mint_user_api_key:
        url = start_user_api_key_flow(args.forum_base, args.config_dir)
        print("Open this URL while logged into forum.mudita.com, click Authorize, and copy the payload:\n")
        print(url)
        print("\nThen finish with:")
        print("  python3 tools/update-forum-release.py --finish-user-api-key '<copied-base64-payload>'")
        return 0

    if args.finish_user_api_key:
        key_path = finish_user_api_key_flow(args.config_dir, args.finish_user_api_key)
        print(f"Saved User API Key to {key_path}")
        client = ForumClient(args.forum_base, user_api_key=read_secret_file(key_path))
        test_url = args.apk_url or "https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk"
        print(json.dumps(check_auth(client, test_apk_url=test_url), indent=2))
        return 0

    cookie, user_api_key = resolve_credentials(args)
    client = ForumClient(
        args.forum_base,
        cookie=cookie,
        user_api_key=user_api_key,
    )

    if args.check_auth:
        test_url = args.apk_url or "https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk"
        print(json.dumps(check_auth(client, test_apk_url=test_url), indent=2))
        return 0

    if not args.topic_id:
        print("Error: --topic-id (or MUDITA_FORUM_TOPIC_ID) is required.", file=sys.stderr)
        return 2

    version = args.version or ""
    apk_url = args.apk_url or ""
    checksum = args.checksum or ""
    notes = ""

    if args.from_gh_release:
        gh_ver, gh_url, gh_sha, gh_notes = load_from_gh_release(args.from_gh_release, args.gh_repo)
        version = version or gh_ver
        apk_url = apk_url or gh_url
        checksum = checksum or gh_sha
        notes = gh_notes

    if args.apk_file:
        checksum = sha256_file(args.apk_file)

    if args.notes_file:
        notes = args.notes_file.read_text(encoding="utf-8")
    elif args.notes is not None:
        notes = args.notes

    if not version or not apk_url or not checksum:
        print(
            "Error: --version, --apk-url, and --checksum (or --apk-file / --from-gh-release) are required.",
            file=sys.stderr,
        )
        return 2

    res = update_forum_release(
        client,
        topic_id=args.topic_id,
        version=version,
        apk_url=apk_url,
        checksum=checksum,
        notes=notes,
        dry_run=args.dry_run,
        skip_validation=args.skip_validation,
        force_notes=args.force_notes,
        post_fallback=not args.no_post_fallback,
    )
    print(json.dumps(res, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
