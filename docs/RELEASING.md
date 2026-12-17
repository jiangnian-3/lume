# Releasing Lume

## Trust boundaries

APK installation and metadata authentication use separate keys. APKs retain the Android release certificate so the system installer can verify same-package upgrades. The updater's JSON metadata and `docs/packs/hosts.json` use a dedicated offline Ed25519 key pinned by `keyId` and a raw public key in `SignedMetadataVerifier`; the metadata private key must never be put in Git, GitHub Actions secrets, workflow artifacts, release assets, prompts, or logs. The app verifies the exact UTF-8 bytes before parsing them. The detached `.sig` file is a strict JSON envelope with exactly `keyId` and Base64 `signature` fields.

The current release metadata signer is identified by `lume-metadata-2026-12-18`. Its private key is kept in a local protected secret store and is selected by the `LUME_METADATA_SIGNING_KEY` path environment variable. The release APK signing certificate is SHA-256 `5e350e02cdad96de98b0ffff8e941ea0210ad1bfa73a029f5d9282c9df2a79d1`; it is not the metadata trust key. Rotating metadata keys requires an App update that temporarily pins old and new key IDs, followed by signing with the new key; do not rotate through remote JSON.

The updater accepts only its own package, flavor and release tag. It requires an increasing positive `versionCode`, a repository release URL in the expected tag/asset path, and an exact APK size and SHA-256 match before opening Android's installer. The system installer still verifies package identity and the APK signing certificate and asks the user to confirm.

## Address-only hosts metadata

`docs/packs/hosts.json` may change only the constrained address fields validated by `HostOverrides`; it cannot change parsers, headers, authentication, scripts or code. After editing it, sign the exact file bytes offline and commit both files:

```bash
LUME_METADATA_SIGNING_KEY=/path/to/offline/metadata-ed25519.pem \
  tools/sign_hosts_document.sh docs/packs/hosts.json
python3 tools/verify_hosts_signature.py
```

The verification command is also run in release CI. It validates the envelope key ID, signature, schema, monotonic config version, validity interval and file-size limits. Keep `hosts.json` and `hosts.json.sig` in the same commit. Do not publish a signature made for a different byte sequence.

## App release flow

The **Release** workflow builds all three signed flavors, verifies the APK certificate/version, creates the exact-byte update manifest, and retains the APKs and unsigned manifest as a workflow artifact. It creates a **draft** GitHub release containing all signed APK assets; drafts are not visible to ordinary updater clients. The release remains a draft until the offline metadata signature is attached.

1. Increment `lume.versionCode` and update `lume.versionName` in `gradle.properties`; add release notes in `docs/releases/vX.Y.Z.md`.
2. For the `zh-cn` distribution, tag the intended commit and push to `fork` (`jiangnian-3/lume`), for example `git tag vX.Y.Z-zh <commit> && git push fork vX.Y.Z-zh`. The release workflow checks the tag against `versionName`.
3. Download the workflow artifact `lume-vX.Y.Z-zh` and unpack it to a local directory. Confirm the matching draft release contains the three APK assets. Do not make the draft public yet.
4. Authenticate GitHub CLI to the distribution account and run the offline finalizer from the repository checkout:

```bash
LUME_METADATA_SIGNING_KEY=/path/to/offline/metadata-ed25519.pem \
  tools/finalize_signed_release.sh app vX.Y.Z-zh /path/to/unpacked/lume-vX.Y.Z-zh
```

The script checks the manifest against each local APK and the draft's uploaded APK names, signs the exact manifest bytes with the pinned offline key, uploads `lume-updates.json` and its `.sig`, and only then publishes the release. A failed check leaves the draft unpublished. The release is never updater-visible before both the APK set and signed manifest exist.

The one-time GitHub Actions secrets are used only to sign the APKs and build optional tracker settings: `LUME_KEYSTORE_BASE64`, `LUME_STORE_PASSWORD`, `LUME_KEY_ALIAS`, `LUME_KEY_PASSWORD`, and optional AniList/Shikimori/MAL client IDs. The metadata signing key is deliberately absent from Actions. Workflows from forks receive no signing secrets.

### Local APK build (not the required CI release path)

Local release builds read `LUME_STORE_FILE`, `LUME_STORE_PASSWORD`, `LUME_KEY_ALIAS` and `LUME_KEY_PASSWORD` from the user's Gradle properties; tracker IDs come from `local.properties`. Those files stay out of the repository. For Phase 3 integration, use the `zh-cn` GitHub Actions workflow rather than grinding a local Gradle build.

## Translate add-on release

The offline translation add-on (`com.lume.translate`, `translate-addon/`) has a separate `translate-vX.Y.Z` tag, APK and update manifest. Its Release workflow creates a draft with the signed APK and leaves the manifest unsigned as a workflow artifact. After downloading the artifact, run the same offline signing/publish step, but the release is not marked latest:

```bash
LUME_METADATA_SIGNING_KEY=/path/to/offline/metadata-ed25519.pem \
  tools/finalize_signed_release.sh translate translate-vX.Y.Z /path/to/unpacked/lume-translate-vX.Y.Z
```

The add-on manifest uses package `com.lume.translate`, its separate `versionCode`, and one `translate` asset. The updater discovers it through the newest non-draft `translate-v*` release. Do not publish an add-on draft before signing its manifest.

## Release workflow setup and checks

In repository Settings → Secrets and variables → Actions, configure the APK release keystore/password/alias and optional tracker IDs. Set `LUME_RELEASE_FROM_CI=true` only if each pushed release tag should start the signed APK build; otherwise dispatch the workflow manually with a tag that already exists.

CI checks the repository, tag shape/version, `hosts.json` signature, APK signing certificate, package/version, and the manifest's sizes/digests. It uploads the outputs as a workflow artifact and creates a draft release. `tools/finalize_signed_release.sh` is the sole step that makes an updater-compatible public release, after the offline signature is attached. Never manually publish an unsigned manifest or attach a signature before confirming it covers the exact manifest bytes.

A lost APK signing key means users cannot install over the existing package. A lost metadata key requires a trusted App update that pins a replacement key. Keep encrypted/offline backups of each key separately; never store either private key in this repository.
