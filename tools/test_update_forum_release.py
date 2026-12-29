#!/usr/bin/env python3
"""Unit tests for tools/update-forum-release.py (offline, stdlib-only)."""

from __future__ import annotations

import importlib.util
import sys
import unittest
from pathlib import Path
from typing import Any

SCRIPT_PATH = Path(__file__).with_name("update-forum-release.py")
SPEC = importlib.util.spec_from_file_location("update_forum_release", SCRIPT_PATH)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
sys.modules["update_forum_release"] = MOD
SPEC.loader.exec_module(MOD)

SHA_OLD = "a" * 64
SHA_NEW = "b" * 64


class FakeForumClient:
    def __init__(
        self,
        review: dict[str, Any],
        *,
        authenticated: bool = True,
        existing_posts: list[tuple[int, int, str, str, str]] | None = None,
        create_audit_on_update: bool = True,
        checksum_match: bool = True,
        link_valid: bool = True,
    ) -> None:
        self.review = dict(review)
        self.is_authenticated = authenticated
        # (post_id, post_number, username, prefix_block, editable_raw)
        self.posts: list[tuple[int, int, str, str, str]] = list(
            existing_posts or [(100, 1, "kongeskog", "", "initial")]
        )
        self.create_audit_on_update = create_audit_on_update
        self.checksum_match = checksum_match
        self.link_valid = link_valid
        self.calls: list[tuple[str, Any]] = []

    def get_review(self, topic_id: int) -> dict[str, Any]:
        self.calls.append(("get_review", topic_id))
        return dict(self.review)

    def get_topic_stream(self, topic_id: int) -> list[int]:
        self.calls.append(("get_topic_stream", topic_id))
        return [pid for pid, _, _, _, _ in self.posts]

    def get_posts(self, topic_id: int, post_ids: list[int]) -> list[dict[str, Any]]:
        self.calls.append(("get_posts", list(post_ids)))
        wanted = set(post_ids)
        return [
            {"id": pid, "post_number": pnum, "username": uname}
            for pid, pnum, uname, _, _ in self.posts
            if pid in wanted
        ]

    def get_post_raw(self, post_id: int) -> str:
        self.calls.append(("get_post_raw", post_id))
        for pid, _, _, _, editable in self.posts:
            if pid == post_id:
                return editable
        raise KeyError(post_id)

    def get_raw_with_prefix(self, topic_id: int, post_number: int) -> str:
        self.calls.append(("get_raw_with_prefix", (topic_id, post_number)))
        for _, pnum, _, prefix, editable in self.posts:
            if pnum == post_number:
                if prefix and editable:
                    return f"{prefix}\n\n{editable}"
                return prefix or editable
        raise KeyError(post_number)

    def validate_link(self, url: str) -> dict[str, Any]:
        self.calls.append(("validate_link", url))
        return {"valid": self.link_valid, "is_direct_download": True}

    def compute_checksum(self, url: str, user_checksum: str) -> dict[str, Any]:
        self.calls.append(("compute_checksum", (url, user_checksum)))
        return {
            "valid_download": True,
            "user_checksum_match": self.checksum_match,
            "checksum": user_checksum if self.checksum_match else ("c" * 64),
        }

    def update_review(self, topic_id: int, payload: dict[str, Any]) -> dict[str, Any]:
        self.calls.append(("update_review", (topic_id, payload)))
        old_ver = self.review["apk_version"]
        old_sha = self.review["apk_checksum"]
        new_ver = payload["review"]["apk_version"]
        new_sha = payload["review"]["apk_checksum"]
        self.review.update(payload["review"])
        if self.create_audit_on_update:
            next_id = self.posts[-1][0] + 1
            next_num = self.posts[-1][1] + 1
            lines = [f"{MOD.AUDIT_START}", "> **Review updated by @kongeskog**", ">"]
            if old_ver != new_ver:
                lines.append(f"> - **Version**: `{old_ver}` → `{new_ver}`")
            if old_sha != new_sha:
                lines.append(f"> - **Checksum**: `{old_sha}` → `{new_sha}`")
            lines.append(MOD.AUDIT_END)
            audit_prefix = "\n".join(lines)
            # Matches real Mudita Forum behavior: editable raw starts empty, prefix lives in /raw.
            self.posts.append((next_id, next_num, "kongeskog", audit_prefix, ""))
        return {"review": dict(self.review)}

    def verify_now(self, topic_id: int) -> dict[str, Any]:
        self.calls.append(("verify_now", topic_id))
        return {"success": True, "verification": {"consistency_status": "consistent"}}

    def update_post(self, post_id: int, raw: str, edit_reason: str) -> dict[str, Any]:
        self.calls.append(("update_post", (post_id, raw, edit_reason)))
        for idx, (pid, pnum, uname, prefix, _) in enumerate(self.posts):
            if pid == post_id:
                self.posts[idx] = (pid, pnum, uname, prefix, raw)
                break
        return {"post": {"id": post_id}}

    def create_post(self, topic_id: int, raw: str) -> dict[str, Any]:
        self.calls.append(("create_post", (topic_id, raw)))
        next_id = self.posts[-1][0] + 1
        next_num = self.posts[-1][1] + 1
        self.posts.append((next_id, next_num, "kongeskog", "", raw))
        return {"id": next_id}


def sample_review(*, author_is_developer: bool = True) -> dict[str, Any]:
    return {
        "id": 181,
        "topic_id": 16492,
        "username": "kongeskog",
        "apk_version": "0.2.7",
        "apk_link": "https://github.com/kongeskog/still/releases/download/v0.2.7/still-0.2.7.apk",
        "apk_checksum": SHA_OLD,
        "app_description": "Still description",
        "known_issues": "- Early software",
        "screenshot_urls": ["https://forum.mudita.com/uploads/1.png"],
        "icon_url": "https://raw.githubusercontent.com/kongeskog/still/main/docs/icon.png",
        "mmd_dedicated": True,
        "author_is_developer": author_is_developer,
        "author_rating": None if author_is_developer else 5,
    }


class UpdateForumReleaseTest(unittest.TestCase):
    def test_payload_preserves_existing_fields_and_respects_developer_flag(self) -> None:
        dev_payload = MOD.build_review_update_payload(
            sample_review(author_is_developer=True),
            version="0.2.8",
            apk_url="https://example.com/still-0.2.8.apk",
            checksum=f"sha256:{SHA_NEW.upper()}",
        )
        r = dev_payload["review"]
        self.assertEqual(r["apk_version"], "0.2.8")
        self.assertEqual(r["apk_checksum"], SHA_NEW)
        self.assertEqual(r["app_description"], "Still description")
        self.assertEqual(r["known_issues"], "- Early software")
        self.assertEqual(r["screenshot_urls"], ["https://forum.mudita.com/uploads/1.png"])
        self.assertTrue(r["mmd_dedicated"])
        self.assertNotIn("author_rating", r)

        reviewer_payload = MOD.build_review_update_payload(
            sample_review(author_is_developer=False),
            version="0.2.8",
            apk_url="https://example.com/still-0.2.8.apk",
            checksum=SHA_NEW,
        )
        self.assertEqual(reviewer_payload["review"]["author_rating"], 5)

    def test_end_to_end_updates_review_and_appends_notes_to_audit_post(self) -> None:
        client = FakeForumClient(sample_review())
        res = MOD.update_forum_release(
            client,
            topic_id=16492,
            version="0.2.8",
            apk_url="https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk",
            checksum=SHA_NEW,
            notes="## What's New\n- Fixed stuck call state",
            poll_attempts=2,
            poll_delay_secs=0,
        )
        self.assertTrue(res["review_updated"])
        self.assertEqual(res["verification"]["consistency_status"], "consistent")
        self.assertTrue(res["comment_updated"])
        self.assertEqual(res["comment_post_id"], 101)
        self.assertEqual(client.get_post_raw(101), "## What's New\n- Fixed stuck call state")
        full_raw = client.get_raw_with_prefix(16492, 2)
        self.assertIn(MOD.AUDIT_START, full_raw)
        self.assertIn(MOD.AUDIT_END, full_raw)
        self.assertTrue(full_raw.endswith("## What's New\n- Fixed stuck call state"))

    def test_idempotent_rerun_skips_review_put_and_duplicate_notes(self) -> None:
        client = FakeForumClient(sample_review())
        url = "https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk"
        notes = "## What's New\n- Fixed stuck call state"
        MOD.update_forum_release(
            client, topic_id=16492, version="0.2.8", apk_url=url, checksum=SHA_NEW, notes=notes,
            poll_attempts=1, poll_delay_secs=0,
        )
        client.calls.clear()
        res2 = MOD.update_forum_release(
            client, topic_id=16492, version="0.2.8", apk_url=url, checksum=SHA_NEW, notes=notes,
            poll_attempts=1, poll_delay_secs=0,
        )
        self.assertFalse(res2["review_updated"])
        self.assertFalse(res2["comment_updated"])
        self.assertEqual(res2["comment_post_id"], 101)
        self.assertFalse(any(name == "update_review" for name, _ in client.calls))
        self.assertFalse(any(name == "update_post" for name, _ in client.calls))

    def test_checksum_mismatch_aborts_before_updating_review(self) -> None:
        client = FakeForumClient(sample_review(), checksum_match=False)
        with self.assertRaises(MOD.ForumError):
            MOD.update_forum_release(
                client,
                topic_id=16492,
                version="0.2.8",
                apk_url="https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk",
                checksum=SHA_NEW,
                notes="notes",
                poll_attempts=1,
                poll_delay_secs=0,
            )
        self.assertFalse(any(name == "update_review" for name, _ in client.calls))

    def test_dry_run_requires_no_auth_and_makes_no_writes(self) -> None:
        client = FakeForumClient(sample_review(), authenticated=False)
        res = MOD.update_forum_release(
            client,
            topic_id=16492,
            version="0.2.8",
            apk_url="https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk",
            checksum=SHA_NEW,
            notes="notes",
            dry_run=True,
        )
        self.assertTrue(res["dry_run"])
        self.assertFalse(res["review_updated"])
        self.assertEqual([name for name, _ in client.calls], ["get_review"])

    def test_checksum_only_refresh_does_not_duplicate_release_notes(self) -> None:
        client = FakeForumClient(sample_review())
        url = "https://github.com/kongeskog/still/releases/download/v0.2.8/still-0.2.8.apk"
        notes = "## What's New\n- Fixed stuck call state"
        MOD.update_forum_release(
            client, topic_id=16492, version="0.2.8", apk_url=url, checksum=SHA_NEW, notes=notes,
            poll_attempts=1, poll_delay_secs=0,
        )
        client.calls.clear()
        sha_ci = "d" * 64
        res2 = MOD.update_forum_release(
            client, topic_id=16492, version="0.2.8", apk_url=url, checksum=sha_ci, notes=notes,
            poll_attempts=1, poll_delay_secs=0,
        )
        self.assertTrue(res2["review_updated"])
        self.assertFalse(res2["comment_updated"])
        self.assertEqual(res2["comment_post_id"], 101)
        self.assertFalse(any(name == "create_post" for name, _ in client.calls))

    def test_cookie_formatter_accepts_raw_token_or_header(self) -> None:
        self.assertEqual(MOD.format_cookie_header("abc123"), "_t=abc123")
        self.assertEqual(MOD.format_cookie_header("_t=abc123; _forum_session=xyz"), "_t=abc123; _forum_session=xyz")

    def test_user_api_key_rsa_roundtrip_and_nonce_check(self) -> None:
        import base64, json, subprocess, tempfile, urllib.parse
        with tempfile.TemporaryDirectory() as td:
            cfg = Path(td)
            url = MOD.start_user_api_key_flow("https://forum.mudita.com", cfg)
            parsed = urllib.parse.urlparse(url)
            qs = urllib.parse.parse_qs(parsed.query)
            pub_pem = qs["public_key"][0]
            nonce = qs["nonce"][0]

            plain = json.dumps({"key": "deadbeef1234", "nonce": nonce, "api": 4}).encode("utf-8")
            pub_file = cfg / "pub.pem"
            in_file = cfg / "in.json"
            pub_file.write_text(pub_pem, encoding="utf-8")
            in_file.write_bytes(plain)
            enc = subprocess.run(
                [
                    "openssl", "pkeyutl", "-encrypt",
                    "-pubin", "-inkey", str(pub_file),
                    "-pkeyopt", "rsa_padding_mode:pkcs1",
                    "-in", str(in_file),
                ],
                check=True,
                capture_output=True,
            ).stdout
            key_path = MOD.finish_user_api_key_flow(cfg, base64.b64encode(enc).decode("ascii"))
            self.assertEqual(MOD.read_secret_file(key_path), "deadbeef1234")
            self.assertFalse((cfg / "pending-key.json").exists())


if __name__ == "__main__":
    unittest.main()
