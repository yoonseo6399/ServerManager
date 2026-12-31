# Release checklist

1. Update `VERSION` using `major.minor.patch` for stable or `major.minor.patch-beta.N` for BETA. BETA tags must be GitHub prereleases with `--latest=false`.
2. Run frontend build, `./gradlew test bootJar`, and `python3 scripts/test-bootstrap.py` after packaging.
3. Build with `python3 scripts/package-macos.py` then `python3 scripts/package-runner.py`, and sign with `python3 scripts/prepare-release.py`.
4. Publish the matching manager PKG, Mac and Windows runner ZIPs, JAR, `update.properties`, `update.sig`, and `SHA256SUMS` together under tag `v<version>`.
5. Never replace published version assets; issue a higher version for fixes.

`.release-keys/private.der` is a release-only Ed25519 private key. Never commit it, package it, or send it to issue reports. The public key in `src/main/resources/update-public-key.der` pins the update publisher. Back up the private key privately. Key rotation requires a separately distributed installer unless a future trusted key-rotation protocol is added.

The GitHub Actions release workflow needs the `UPDATE_SIGNING_KEY` encrypted repository secret (base64 PKCS#8 DER). Setting this secret requires the owner's explicit approval. Without it, publish locally signed releases; installed apps can still download and apply them automatically.

Automated application updates intentionally preserve the launcher and bundled Java. Increase the update protocol when a new bootstrap/runtime is required, and provide a new installer.

BETA builds check prereleases as well as stable releases; stable builds only check stable releases. First BETA installation requires its PKG (the 0.3.0 launcher only understands numeric versions). macOS bundle/package metadata uses the numeric core; version.txt, signed manifests and the application show the full BETA version.

## When GitHub assigns no Mac

The release job waits for a `macos-15` computer and is cancelled after 15 minutes without one ("not acquired by Runner"). Nothing is published then. Either run the failed job again, or go through its steps on a Mac (done for beta.67):

1. Check out the pushed commit with no local changes and run the steps of the `release` job in `release.yml` up to `test-bootstrap.py`. Packaging needs Python 3.12 or newer. Run the suite with `-PtestProcessors=3` too: GitHub's Macs have three processors.
2. Without the private key, let GitHub sign the manifest alone: a branch with `signing/update.properties` and a small Linux job that compares the file with the expected text, signs it with the secret and keeps `update.sig` as an artifact. `ci/beta67-manifest-signed` is an example.
3. Put the JAR, `update.properties` and `update.sig` into `dist/`, write `SHA256SUMS` like `prepare-release.py` does, and check the signature with `src/main/resources/update-public-key.der`.
4. Cancel the waiting run, so that only one side can publish. Then `gh release create v<version> --target <commit> … --prerelease --latest=false` with the nine files of the workflow. The tag appears together with the complete release.
5. The new tag starts the workflow again. It finds the release and keeps its files.
