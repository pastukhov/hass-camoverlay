# Android releases

CamOverlay publishes signed APKs using stable asset names.

| App | Asset | Android package |
| --- | --- | --- |
| Android TV | `CamOverlay-TV.apk` | `com.local.camoverlay.intercom` |
| Android phone | `CamOverlay-Remote.apk` | `com.local.camoverlay.remote` |

Open the fork's [releases](https://github.com/pastukhov/hass-camoverlay/releases/latest) in an updater or enter the repository URL in Komi Store. Select the APK corresponding to the installed package when the updater asks for an asset. On Android TV, the same TV APK can be downloaded directly and opened in the device's package installer if the updater's UI is unavailable. In [Obtainium](https://github.com/ImranR98/Obtainium), use the GitHub repository URL and an APK filter of `CamOverlay-TV\.apk$` or `CamOverlay-Remote\.apk$` to choose between the two assets.

Each package keeps its existing signing certificate. For tags after the original `v1.3.0`, both APKs use the tag without the leading `v` as Android `versionName`. Their common `versionCode` is `MAJOR * 1000000 + MINOR * 1000 + PATCH`. For example, `v1.3.1` gives version `1.3.1` and code `1003001`, above the previous TV code 113 and phone code 2. Use increasing stable tags, with minor and patch components at most 999 and a resulting code at most 2100000000. Rebuilding the same tag produces the same version metadata. Public releases include a SHA-256 manifest and a source revision.

## Build and publish

1. After review, push a stable version tag such as `v1.3.1` in the fork. The **Build Android APKs** workflow runs both suites and uploads ZIP-aligned unsigned APKs. Branch builds use the manifest versions for development. The workflow runner needs no persistent signing keys.
2. Check the successful tag run's repository, tag and full head SHA. Download `camoverlay-apks-<tag>-<full-head-sha>` from that run. Compare its ZIP SHA-256 with the artifact digest returned by the GitHub Actions API before extracting it into a new directory. Export both local signing key paths and passwords as documented in [TV build](../android/README.md) and [phone build](../remote/README.md).
3. From the reviewed source, run `release/sign-apks.sh <artifact-dir> <tag> <full-reviewed-sha> <new-output-dir>`. The helper checks the source revision, unsigned checksums, package IDs, APK versions and the two installed certificates before writing the release files. Keep private signing material outside the checkout.
4. Publish the contents of the resulting directory as versioned release assets on the matching tag. Verify the public asset SHA-256 sums before directing an updater to the release.

The current release build publishes the API 17 TV package and the API 26 phone package. Select other build variants explicitly when preparing a separate release.
