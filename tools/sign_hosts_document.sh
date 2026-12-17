#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: LUME_METADATA_SIGNING_KEY=<offline-private-key.pem> $0 docs/packs/hosts.json" >&2
  exit 2
fi
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
payload="$(realpath "$1")"
python3 "$root/tools/sign_metadata.py" --input "$payload" --output "$payload.sig" --private-key "$LUME_METADATA_SIGNING_KEY"

# The Android instrumentation test uses the exact production document and envelope. Keep the
# public test fixture in sync, then verify both the app pin and the bytes before reporting success.
if [[ "$payload" == "$root/docs/packs/hosts.json" ]]; then
  fixture="$root/app/src/androidTest/assets/update"
  mkdir -p "$fixture"
  cp "$payload" "$fixture/hosts.json"
  cp "$payload.sig" "$fixture/hosts.json.sig"
  python3 "$root/tools/verify_hosts_signature.py"
fi
