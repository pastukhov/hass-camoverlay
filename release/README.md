# Android releases

CamOverlay publishes signed APKs using stable asset names.

| App | Asset | Android package |
| --- | --- | --- |
| Android TV | `CamOverlay-TV.apk` | `com.local.camoverlay.intercom` |
| Android phone | `CamOverlay-Remote.apk` | `com.local.camoverlay.remote` |

Open the fork's [releases](https://github.com/pastukhov/hass-camoverlay/releases/latest) in an updater or enter the repository URL in Komi Store. Select the APK corresponding to the installed package when the updater asks for an asset. On Android TV, the same TV APK can be downloaded directly and opened in the device's package installer if the updater's UI is unavailable. In [Obtainium](https://github.com/ImranR98/Obtainium), use the GitHub repository URL and an APK filter of `CamOverlay-TV\.apk$` or `CamOverlay-Remote\.apk$` to choose between the two assets.

Each package keeps its existing signing certificate. Increase its Android `versionCode` for subsequent builds of that package. Public releases include a SHA-256 manifest and a source revision.

## Build and publish

1. After review, push the source to a `release-build/*` branch or a version tag in the fork. The **Build Android APKs** workflow runs both suites and uploads ZIP-aligned unsigned APKs. The workflow runner needs no persistent signing keys.
2. Check the successful run's repository and full head SHA. Download that run's artifact ZIP. Compare its SHA-256 with the artifact digest returned by the GitHub Actions API before extracting it into a new directory. Export both local signing key paths and passwords as documented in [TV build](../android/README.md) and [phone build](../remote/README.md).
3. From the reviewed source, run `release/sign-apks.sh <artifact-dir> <full-reviewed-sha> <new-output-dir>`. The helper checks the source revision, unsigned checksums, package IDs and the two installed certificates before writing the release files. Keep private signing material outside the checkout.
4. Publish the contents of the resulting directory as versioned release assets on the matching tag. Verify the public asset SHA-256 sums before directing an updater to the release.

The current release build publishes the API 17 TV package and the API 26 phone package. Select other build variants explicitly when preparing a separate release.
