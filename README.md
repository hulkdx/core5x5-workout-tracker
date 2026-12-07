<p align="center">
  <a href="https://apps.apple.com/us/app/core5x5-workout-tracker/id6829464356"><img src="https://developer.apple.com/assets/elements/badges/download-on-the-app-store.svg" alt="Download on the App Store" height="55" align="middle"></a>
  <a href="https://play.google.com/store/apps/details?id=com.hulkdx.core5x5"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" alt="Get it on Google Play" height="60" align="middle"></a>
</p>

# Core5x5: Workout Tracker

A 5×5 strength-training tracker for Android and iOS, built with Kotlin Multiplatform and Compose Multiplatform.


## Build

Use JDK 21 and an Android SDK for Android builds. Open this repository root in
Android Studio or run its Gradle wrapper:

```bash
./gradlew :androidApp:assembleDebug
```

For iOS, open [Core5x5.xcodeproj](iosApp/Core5x5.xcodeproj) in Xcode and run the `Core5x5` scheme. Running on a physical device requires your own signing configuration.

The Xcode build phase invokes Gradle to build `Core5x5Shared`. iOS development
requires macOS, Xcode and an installed simulator runtime for simulator runs.

### Running in Xcode - Java mismatch

If you want to run the code in xcode and java version mismatches, run the following line:

```sh
echo JAVA_HOME=\'/Applications/Android Studio.app/Contents/jbr/Contents/Home\' > ios/.env
```

## iOS beta and production releases

The shared `Core5x5` scheme keeps the production bundle ID
(`com.hulkdx.core5x5`). The `Core5x5Beta` scheme uses the release-optimized
`Beta` configuration, bundle ID `com.hulkdx.core5x5.beta` and home-screen
name "Core5x5 Beta". Both variants use the same source code and app icon,
but iOS keeps their local workout data and preferences separate.

Before merging the beta workflow change, complete the one-time Apple setup:

1. In [Apple Developer Identifiers](https://developer.apple.com/account/resources/identifiers/list),
   register an explicit App ID for `com.hulkdx.core5x5.beta`.
2. In [App Store Connect](https://appstoreconnect.apple.com/apps), create a new
   iOS app record named Core5x5 Beta with that bundle ID and a unique SKU
   (for example `core5x5-beta`). Do not change the existing production record.
3. Create an App Store distribution provisioning profile named exactly
   `Core5x5 Beta App Store CI` for the beta App ID, using the existing CI
   Apple Distribution certificate. The existing App Store Connect API key
   must have access to the new app and provisioning profile.
4. In the beta app's TestFlight tab, add an internal tester group and testers.
   Enable automatic distribution for the group if desired. External testers
   may require Beta App Review.

The existing [iOS workflow](.github/workflows/push-ios.yml) uploads the beta
variant on every push to `main`. To upload a production build, open
Actions > Deploy to App Store Connect > Run workflow, select `main` and run
it manually. Select the resulting production build in the existing production
app's App Store release record. A beta build cannot be promoted to production
because its bundle ID is different. Both paths reuse the existing version
counter and signing secrets; no new secrets are required if the key and
certificate have access to both apps.

On a Mac, check both configurations with:

```bash
xcodebuild -project iosApp/Core5x5.xcodeproj -scheme Core5x5 \
  -configuration Release -showBuildSettings
xcodebuild -project iosApp/Core5x5.xcodeproj -scheme Core5x5Beta \
  -configuration Beta -showBuildSettings
```

Check the resolved `PRODUCT_BUNDLE_IDENTIFIER` in each output. The beta
configuration must also resolve `KOTLIN_FRAMEWORK_BUILD_TYPE = Release`.
CI checks the archived bundle ID (and beta display name) before uploading.
After the first beta build is processed, install it from the separate beta
TestFlight record alongside the production app. Verify that opening and
logging a workout in one app does not change the other's local history.

## Code and tests

[Feature modules](feature/) own application behavior and presentation;
[core UI](core/ui/) owns reusable visual components. `shared/` composes
the app and native hosts; dependency versions live in
[the version catalog](gradle/libs.versions.toml).

Run focused Kotlin tests with `./gradlew :feature:workout:testAndroidHostTest`.
On-disk Room tests use `:feature:workout:connectedAndroidTest` with an Android
device/emulator or `:feature:workout:iosSimulatorArm64Test` on macOS. Shared Compose
journeys use `:ui-test:connectedAndroidTest` and `:ui-test:iosSimulatorArm64Test`;
their test-host reopening checks do not simulate native process termination.

## Screenshot tests

To validate screenshots:
```bash
./gradlew :screenshot-test:android:validateDebugScreenshotTest
```

To record screenshots:

```bash
./gradlew :screenshot-test:android:updateDebugScreenshotTest
```

Updating references accepts the current rendered previews as the new baseline. Review the changed images before committing them.

Android declarations and references live in [screenshot-test/android/](screenshot-test/android/).
The simulator-only Kotlin fixtures, dedicated Swift host, tests and references
live in [screenshot-test/ios/](screenshot-test/ios/).

For native iOS snapshots, select the shared `Core5x5Snapshots` scheme in the
existing Xcode project and run Test, or run from this repository root:

```bash
xcodebuild test \
  -project iosApp/Core5x5.xcodeproj \
  -scheme Core5x5Snapshots \
  -configuration Snapshot \
  -destination 'platform=iOS Simulator,name=iPhone 16,OS=18.6' \
  -parallel-testing-enabled NO \
  -only-testing:Core5x5SnapshotTests \
  CODE_SIGNING_ALLOWED=NO
```

The scheme launches `Core5x5SnapshotHost`, which builds `Core5x5Screenshots` through
`:screenshot-test:ios:embedAndSignAppleFrameworkForXcode`. It does not launch the
production app. To record references, append
`CORE5X5_RECORD_SNAPSHOTS=YES`; recording deliberately reports failures. Review
the images in [the reference directory](screenshot-test/ios/tests/Snapshots/ScreenSnapshotTests/),
then rerun with recording off. Match Xcode, SDK, device, runtime and display
settings; existing references use Xcode 27.1 (27A9275), the iOS 27.1 SDK and
iPhone 16 / iOS 18.6, with English/US and portrait orientation.

Fixtures and screenshot baselines live in this repository; builds and static
captures do not replace native interaction/lifecycle checks.

## License

[MIT](LICENSE)
