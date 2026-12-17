#!/usr/bin/env python3
"""Verify exact hosts.json bytes with the app's pinned Ed25519 metadata key."""
from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
VERIFIER = ROOT / "core/data/src/main/java/com/lume/app/data/update/SignedMetadataVerifier.kt"
PAYLOAD = ROOT / "docs/packs/hosts.json"
SIGNATURE = ROOT / "docs/packs/hosts.json.sig"
ANDROID_FIXTURE = ROOT / "app/src/androidTest/assets/update"
MAX_PAYLOAD_BYTES = 256 * 1024
MAX_ENVELOPE_BYTES = 4096
ED25519_SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")


def pinned_key() -> tuple[str, bytes]:
    source = VERIFIER.read_text(encoding="utf-8")
    key_id = re.search(r'CURRENT_KEY_ID\s*=\s*"([a-z0-9][a-z0-9._-]{0,63})"', source)
    public = re.search(r'CURRENT_PUBLIC_KEY\s*=\s*"([A-Za-z0-9+/=]+)"', source)
    if not key_id or not public:
        raise SystemExit("VERIFY_HOSTS_FAIL: app Ed25519 key id/pin was not found")
    try:
        raw = base64.b64decode(public.group(1), validate=True)
    except ValueError as error:
        raise SystemExit(f"VERIFY_HOSTS_FAIL: app key pin is invalid: {error}") from error
    if len(raw) != 32:
        raise SystemExit("VERIFY_HOSTS_FAIL: pinned Ed25519 public key is not 32 bytes")
    return key_id.group(1), raw


def main() -> int:
    key_id, raw_public_key = pinned_key()
    payload = PAYLOAD.read_bytes()
    envelope_bytes = SIGNATURE.read_bytes()
    if len(payload) == 0 or len(payload) > MAX_PAYLOAD_BYTES or len(envelope_bytes) > MAX_ENVELOPE_BYTES:
        raise SystemExit("VERIFY_HOSTS_FAIL: signed metadata is empty or exceeds client limits")
    if (ANDROID_FIXTURE / "hosts.json").read_bytes() != payload or \
       (ANDROID_FIXTURE / "hosts.json.sig").read_bytes() != envelope_bytes:
        raise SystemExit("VERIFY_HOSTS_FAIL: Android runtime fixture differs from published hosts metadata")
    try:
        document = json.loads(payload.decode("utf-8"))
        envelope = json.loads(envelope_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise SystemExit(f"VERIFY_HOSTS_FAIL: invalid UTF-8/JSON: {error}") from error
    if not isinstance(envelope, dict) or set(envelope) != {"keyId", "signature"} or envelope["keyId"] != key_id:
        raise SystemExit("VERIFY_HOSTS_FAIL: signature envelope key id/fields do not match the pinned key")
    try:
        signature = base64.b64decode(envelope["signature"], validate=True)
    except (ValueError, TypeError) as error:
        raise SystemExit(f"VERIFY_HOSTS_FAIL: signature encoding is invalid: {error}") from error
    if len(signature) != 64:
        raise SystemExit("VERIFY_HOSTS_FAIL: Ed25519 signature is not 64 bytes")
    now = int(time.time())
    if not isinstance(document, dict) or document.get("schemaVersion") != 1 or int(document.get("configVersion", 0)) <= 0:
        raise SystemExit("VERIFY_HOSTS_FAIL: schemaVersion/configVersion is invalid")
    if int(document.get("issuedAt", 0)) <= 0 or int(document.get("issuedAt", 0)) > now + 300:
        raise SystemExit("VERIFY_HOSTS_FAIL: issuedAt is missing or too far in the future")
    if int(document.get("expiresAt", 0)) <= now:
        raise SystemExit("VERIFY_HOSTS_FAIL: hosts document is expired")

    with tempfile.TemporaryDirectory(prefix="lume-hosts-verify-") as temporary:
        temp = Path(temporary)
        public_der = temp / "pinned-ed25519.der"
        public_pem = temp / "pinned-ed25519.pem"
        signature_file = temp / "signature.bin"
        public_der.write_bytes(ED25519_SPKI_PREFIX + raw_public_key)
        signature_file.write_bytes(signature)
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(public_der), "-out", str(public_pem)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-rawin", "-pubin", "-inkey", str(public_pem),
             "-sigfile", str(signature_file), "-in", str(PAYLOAD)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    print(
        "VERIFY_HOSTS_OK "
        f"keyId={key_id} configVersion={document['configVersion']} bytes={len(payload)} "
        f"sha256={hashlib.sha256(payload).hexdigest()}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
