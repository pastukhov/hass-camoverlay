# Android releases

CamOverlay publishes signed APKs using stable asset names.

| App | Asset | Android package |
| --- | --- | --- |
| Android TV | `CamOverlay-TV.apk` | `com.local.camoverlay.intercom` |
| Android phone | `CamOverlay-Remote.apk` | `com.local.camoverlay.remote` |

[Open CamOverlay directly in Komi Store](https://komistore.app/app/?repo=pastukhov%2Fhass-camoverlay) or view the [latest release](https://github.com/pastukhov/hass-camoverlay/releases/latest) on GitHub. Select the APK corresponding to the installed package. In Obtainium, set the APK filter to `CamOverlay-TV\.apk$` or `CamOverlay-Remote\.apk$`.

## Publish a release

Push an increasing stable tag in the form `vMAJOR.MINOR.PATCH`, for example `v1.3.2`.

```bash
git tag -a v1.3.2 -m 'CamOverlay 1.3.2'
git push origin refs/tags/v1.3.2
```

On this fork, the workflow runs both test suites, builds both APKs, and signs them with the existing TV and phone certificates. It verifies the package IDs, versions, certificates and checksums, then uploads both APKs, `SHA256SUMS` and `revision.txt` to a draft. The release becomes public after the workflow verifies the uploaded files. Rerunning the workflow can finish an interrupted draft or verify an existing public release. Branch builds produce unsigned APK artifacts for testing.

## Versioning

Both APKs derive Android `versionName` from the tag without its leading `v`. The common `versionCode` is `MAJOR * 1000000 + MINOR * 1000 + PATCH`. Tag `v1.3.2` gives version `1.3.2` and code `1003002`. Minor and patch must be at most 999, and the code must be at most 2100000000. Rebuilding the same tag produces the same version metadata. The published `v1.3.0` uses its original version codes 113 and 2. New release tags must be newer than `v1.3.0`.

## Signing environment

The fork uses the GitHub Actions environment `android-release`, scoped to tags matching `v*`. Configure these environment secrets before enabling publication in another repository, and adjust the repository check in the workflow.

| Secret | Value |
| --- | --- |
| `CAMOVERLAY_TV_KEYSTORE_BASE64` | Base64-encoded existing TV keystore |
| `CAMOVERLAY_TV_KEYSTORE_PASSWORD` | TV keystore password |
| `CAMOVERLAY_REMOTE_KEYSTORE_BASE64` | Base64-encoded existing phone keystore |
| `CAMOVERLAY_REMOTE_KEYSTORE_PASSWORD` | Phone keystore password |

Keep trusted backups of both keystores. The workflow loads them only in the signing step and verifies their certificate fingerprints before publication. For local signing, export the key paths and passwords as documented in [TV build](../android/README.md) and [phone build](../remote/README.md). Run `release/sign-apks.sh <artifact-dir> <tag> <full-reviewed-sha> <new-output-dir>` with the unsigned artifact from that tag.
