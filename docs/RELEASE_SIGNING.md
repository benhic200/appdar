# Manual Google Play release signing

Keep using your own server if possible. If you choose GitHub Actions signing, use the existing **Google Play upload key** (not a new key or Google's distribution key).

1. In repository Settings → Environments, create `play-release`. Restrict deployments to the default branch, enable required review when available, and protect the default branch.
2. Add four environment secrets: `APPDAR_KEYSTORE_BASE64` (base64 of the upload keystore), `APPDAR_KEYSTORE_PASSWORD`, `APPDAR_KEY_ALIAS`, and `APPDAR_KEY_PASSWORD`. Never commit the keystore, passwords, local.properties, or a base64 copy.
3. After the reviewed PR and workflow are merged to the default branch, run **Appdar signed release (manual)** from Actions. Enter a successful regional-pack generation run ID with all four unexpired pack artifacts.
4. Download the signed APK/AAB artifact and compare its cert fingerprint with the Play Console upload certificate. Upload the AAB to an internal test track first. The workflow does not publish to Play automatically.

The release job is manual-only, restricted to the default branch, and uses the protected environment. The decoded key exists in runner temporary storage only during the signing step and is removed when the step exits. Ordinary PR builds never receive signing secrets. GitHub currently uses Android SDK 36; the server SDK 37 configuration is separate until verified on CI.

A base64 encoding is not encryption: treat the encoded key exactly like the original. Google Play App Signing may re-sign the distributed APK with a separate app signing key, so a locally signed APK may not install over a Play-installed copy.

Local signing using local.properties remains supported.

Security note: GitHub Actions secrets are not exposed to public repository visitors, but authorized workflow code can read them. Prefer local signing if you do not need CI signing. If configured, restrict the environment to the reviewed default branch, require approval when possible, protect that branch, and keep a separate upload key. Actions are pinned to verified official commit SHAs; the release workflow checks regional artifact provenance before signing. Never grant signing secrets to pull request builds.
