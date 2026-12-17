#!/usr/bin/env python3
"""Offline-sign exact metadata bytes with the separately pinned Ed25519 key.

The private key is supplied by path and must never be copied to the repository or CI.
The detached signature file is a small JSON envelope containing keyId and base64 signature.
"""
from __future__ import annotations

import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
VERIFIER = ROOT / "core/data/src/main/java/com/lume/app/data/update/SignedMetadataVerifier.kt"


def pinned_key() -> tuple[str, bytes]:
    source = VERIFIER.read_text(encoding="utf-8")
    key_id = re.search(r'CURRENT_KEY_ID\s*=\s*"([a-z0-9][a-z0-9._-]{0,63})"', source)
    public = re.search(r'CURRENT_PUBLIC_KEY\s*=\s*"([A-Za-z0-9+/=]+)"', source)
    if not key_id or not public:
        raise ValueError("Could not find the current Ed25519 key id/public key pin")
    raw = base64.b64decode(public.group(1), validate=True)
    if len(raw) != 32:
        raise ValueError("Pinned Ed25519 public key must be 32 raw bytes")
    return key_id.group(1), raw


def sign_exact_bytes(payload: bytes, private_key: Path, key_id: str) -> bytes:
    active_id, pinned_raw = pinned_key()
    if key_id != active_id:
        raise ValueError(f"Key id must be the active app pin ({active_id})")
    if not payload:
        raise ValueError("Refusing to sign an empty metadata document")
    if not private_key.is_file():
        raise ValueError("Private key file does not exist")

    with tempfile.TemporaryDirectory(prefix="lume-metadata-sign-") as directory:
        work = Path(directory)
        os.chmod(work, 0o700)
        public_der = work / "public.der"
        public_pem = work / "public.pem"
        payload_path = work / "payload.bin"
        signature_path = work / "signature.bin"
        payload_path.write_bytes(payload)
        subprocess.run(
            ["openssl", "pkey", "-in", str(private_key), "-pubout", "-outform", "DER", "-out", str(public_der)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )
        derived = public_der.read_bytes()[-32:]
        if derived != pinned_raw:
            raise ValueError("Private key does not match the public key pinned in the app")
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(public_der), "-out", str(public_pem)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )
        subprocess.run(
            ["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(private_key), "-in", str(payload_path), "-out", str(signature_path)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )
        signature = signature_path.read_bytes()
        if len(signature) != 64:
            raise ValueError("Ed25519 signer returned a non-64-byte signature")
        subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-pubin", "-inkey", str(public_pem), "-rawin", "-in", str(payload_path), "-sigfile", str(signature_path)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )

    envelope = {"keyId": key_id, "signature": base64.b64encode(signature).decode("ascii")}
    return (json.dumps(envelope, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", type=Path, required=True, help="Exact metadata bytes to sign")
    parser.add_argument("--output", type=Path, required=True, help="Detached JSON envelope output")
    parser.add_argument("--private-key", type=Path, required=True, help="Offline Ed25519 PEM private key path")
    parser.add_argument("--key-id", default=None, help="Must equal the app's current pinned key id")
    args = parser.parse_args()
    try:
        key_id = args.key_id or pinned_key()[0]
        payload = args.input.read_bytes()
        envelope = sign_exact_bytes(payload, args.private_key, key_id)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        temporary = args.output.with_name(args.output.name + ".part")
        temporary.write_bytes(envelope)
        os.replace(temporary, args.output)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"SIGN_METADATA_FAIL: {error}", file=__import__("sys").stderr)
        return 1
    import hashlib
    print(f"SIGN_METADATA_OK keyId={key_id} payload_bytes={len(payload)} payload_sha256={hashlib.sha256(payload).hexdigest()} envelope_bytes={len(envelope)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
