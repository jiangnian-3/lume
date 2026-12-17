#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
  echo "Usage: LUME_METADATA_SIGNING_KEY=<offline-key-path> $0 <app|translate> <release-tag> <workflow-artifact-dir>" >&2
  exit 2
fi
kind="$1"
tag="$2"
dist="$(cd "$3" && pwd)"
repo="${GITHUB_REPOSITORY:-jiangnian-3/lume}"
[[ "$repo" == "jiangnian-3/lume" ]] || { echo "Refusing to finalize a release outside jiangnian-3/lume" >&2; exit 1; }
: "${LUME_METADATA_SIGNING_KEY:?set the path to the offline Ed25519 metadata key}"
case "$kind" in
  app)
    [[ "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z][0-9A-Za-z.-]*)?$ ]] || { echo "Invalid app tag" >&2; exit 2; }
    manifest="$dist/lume-updates.json"
    latest=true
    ;;
  translate)
    [[ "$tag" =~ ^translate-v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z][0-9A-Za-z.-]*)?$ ]] || { echo "Invalid translate tag" >&2; exit 2; }
    manifest="$dist/lume-translate-updates.json"
    latest=false
    ;;
  *) echo "Kind must be app or translate" >&2; exit 2 ;;
esac
[[ -s "$manifest" ]] || { echo "Missing unsigned manifest: $manifest" >&2; exit 1; }
command -v gh >/dev/null || { echo "GitHub CLI is required" >&2; exit 1; }
command -v jq >/dev/null || { echo "jq is required" >&2; exit 1; }

release_json="$dist/.release-$tag.json"
trap 'rm -f "$release_json"' EXIT
gh release view "$tag" --repo "$repo" --json databaseId,isDraft,assets > "$release_json"
jq -e '.isDraft == true' "$release_json" >/dev/null || { echo "Refusing to finalize a release that is not a draft" >&2; exit 1; }

python3 - "$kind" "$tag" "$dist" "$manifest" "$release_json" <<'PY'
import hashlib, json, sys
from pathlib import Path
kind, tag, dist, manifest_path, release_path = sys.argv[1:]
root=Path(dist)
m=json.loads(Path(manifest_path).read_text(encoding='utf-8'))
release=json.loads(Path(release_path).read_text(encoding='utf-8'))
package='com.lume.app' if kind=='app' else 'com.lume.translate'
expected_version=tag[1:] if kind=='app' else tag.removeprefix('translate-v')
expected_flavors={'full','manga','ranobe'} if kind=='app' else {'translate'}
if m.get('schemaVersion') != 1 or m.get('tag') != tag or m.get('packageName') != package or m.get('versionName') != expected_version:
    raise SystemExit('Manifest tag/package/version mismatch')
if not isinstance(m.get('versionCode'), int) or m['versionCode'] <= 0 or set(m.get('assets',{})) != expected_flavors:
    raise SystemExit('Manifest versionCode/assets mismatch')
release_assets={asset.get('name') for asset in release.get('assets',[])}
for flavor, asset in m['assets'].items():
    name=asset['name']; path=root/name
    expected_name=f'lume-{tag}-{flavor}.apk' if kind=='app' else f'lume-{tag}.apk'
    if name != expected_name or not path.is_file():
        raise SystemExit(f'Missing or incorrectly named local APK: {name}')
    data=path.read_bytes()
    if len(data) != asset['size'] or hashlib.sha256(data).hexdigest() != asset['sha256']:
        raise SystemExit(f'Local APK differs from signed manifest: {name}')
    if name not in release_assets:
        raise SystemExit(f'Draft release is missing manifest asset: {name}')
print('RELEASE_ARTIFACTS_MATCH_MANIFEST')
PY

signature="${manifest}.sig"
python3 "$(dirname "$0")/sign_metadata.py" --input "$manifest" --output "$signature" --private-key "$LUME_METADATA_SIGNING_KEY"
gh release upload "$tag" "$manifest" "$signature" --repo "$repo" --clobber
release_id="$(jq -r '.databaseId' "$release_json")"
repo="${GITHUB_REPOSITORY:-jiangnian-3/lume}"
gh api --method PATCH "repos/$repo/releases/$release_id" -F draft=false -F "make_latest=$latest" >/dev/null
published="$(gh release view "$tag" --repo "$repo" --json isDraft,assets)"
echo "$published" | jq -e --arg manifest "$(basename "$manifest")" --arg signature "$(basename "$signature")" \
  '.isDraft == false and ([.assets[].name] | index($manifest) != null) and ([.assets[].name] | index($signature) != null)' >/dev/null
printf 'SIGNED_RELEASE_PUBLISHED tag=%s kind=%s\n' "$tag" "$kind"
