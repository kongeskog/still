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
import hashlib
import json
import os
import re
import subprocess
import sys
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
    expected_username: str | None = None,
    post_username: str | None = None,
) -> bool:
    if expected_username and post_username and post_username.lower() != expected_username.lower():
        return False
    if AUDIT_START not in raw or AUDIT_END not in raw:
        return False
    return f"`{version.strip()}`" in raw or version.strip() in raw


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
        data = self.request_json("GET", f"/t/{topic_id}.json")
        stream = data.get("post_stream", {}).get("stream", [])
        return [int(pid) for pid in stream]

    def get_posts(self, topic_id: int, post_ids: list[int]) -> list[dict[str, Any]]:
        if not post_ids:
            return []
        query = "&".join(f"post_ids[]={pid}" for pid in post_ids)
        data = self.request_json("GET", f"/t/{topic_id}/posts.json?{query}")
        return list(data.get("post_stream", {}).get("posts", []))

    def get_post_raw(self, post_id: int) -> str:
        data = self.request_json("GET", f"/posts/{post_id}.json")
        raw = data.get("raw")
        if isinstance(raw, str):
            return raw
        raise ForumError(f"Post {post_id} JSON did not include raw markdown")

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


def find_audit_post(
    client: ForumClient,
    *,
    topic_id: int,
    version: str,
    expected_username: str | None,
    min_post_id: int = 0,
    attempts: int = 5,
    delay_secs: float = 1.5,
) -> tuple[int, str] | None:
    """Locates the newest audit comment matching `version` (and optionally `id > min_post_id`)."""
    for attempt in range(attempts):
        stream = client.get_topic_stream(topic_id)
        candidates = [pid for pid in stream[-10:] if pid > min_post_id] if min_post_id > 0 else stream[-10:]
        if candidates:
            posts = client.get_posts(topic_id, candidates)
            for post in reversed(posts):
                pid = int(post["id"])
                uname = post.get("username")
                if expected_username and uname and uname.lower() != expected_username.lower():
                    continue
                raw = client.get_post_raw(pid)
                if is_matching_audit_post(
                    raw,
                    version=version,
                    expected_username=expected_username,
                    post_username=uname,
                ):
                    return pid, raw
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

    clean_notes = notes.strip()
    if clean_notes:
        audit = find_audit_post(
            client,
            topic_id=topic_id,
            version=version,
            expected_username=author_username,
            min_post_id=prev_last_post_id if result["review_updated"] else 0,
            attempts=poll_attempts,
            delay_secs=poll_delay_secs,
        )
        if audit is not None:
            post_id, raw_audit = audit
            merged = merge_audit_post_with_notes(raw_audit, clean_notes, force=force_notes)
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
        "--cookie",
        default=os.environ.get("MUDITA_FORUM_COOKIE", ""),
        help="Discourse `_t` session cookie (or set MUDITA_FORUM_COOKIE)",
    )
    p.add_argument(
        "--user-api-key",
        default=os.environ.get("MUDITA_FORUM_USER_API_KEY", ""),
        help="Discourse User API Key (or set MUDITA_FORUM_USER_API_KEY)",
    )
    p.add_argument("--dry-run", action="store_true", help="Inspect live review and print payload without writing")
    p.add_argument("--skip-validation", action="store_true", help="Skip /validate-link and /compute-checksum calls")
    p.add_argument("--force-notes", action="store_true", help="Overwrite existing text below the audit block")
    p.add_argument("--no-post-fallback", action="store_true", help="Do not create a standalone reply if no audit post is found")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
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

    client = ForumClient(
        args.forum_base,
        cookie=args.cookie,
        user_api_key=args.user_api_key,
    )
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
