# Native animation performance

One scenario only: reveal the History row's Delete action with a short real
horizontal swipe (70 dp/pt, versus an 88 dp/pt action width), including its
post-release settling. Never press Delete. The tests seed one completed workout
through the actual app UI if history is empty; launch, navigation, seeding and
closing the action are outside the measured interval. Both run ten measured
iterations; Android also warms up compilation. A fixed 750 ms observation window
after the gesture gives the settling animation time to finish. Verify the action
is enabled and the card has moved at least 80 dp/pt; this prevents a no-op swipe
from silently passing. The metrics include the real touch gesture as well as
settling, not just the post-release spring.

Use dedicated test installations (`com.hulkdx.core5x5.performance` on both
platforms); do not change the identifier to the production app. Prefer a clean
installation for comparable data. Use the same physical device, OS, refresh
rate, appearance, locale (English), orientation (portrait), charging/power and
thermal conditions before and after each change. Simulator/emulator runs are
only wiring checks, not representative benchmarks.

## Android (Kotlin / Macrobenchmark)

Connect an unlocked Android 12+ physical device with USB debugging enabled.

```sh
./gradlew :performance-test:android:connectedBenchmarkAndroidTest
```

The benchmark build type mirrors release (R8 and resource shrinking), with
debug signing, a separate app ID and shell profiling enabled. The runner is
in a separate process. No benchmark dependency ships in the release variant.
Macrobenchmark produces frame CPU duration and frame overrun percentiles
(p50/p90/p95/p99), plus Perfetto traces and JSON under the module's
`build/outputs` directory. Positive overrun means a missed deadline.
The app uses partial compilation with three warm-up iterations and no
baseline profile for reproducibility.

## iOS (Swift / XCTest)

Requires Xcode, JDK 21, Ruby and the `xcodeproj` gem (`gem install xcodeproj`
if not installed). Build the actual production host in Release configuration,
overriding its bundle ID to the disposable test ID.

Simulator wiring check, from the repository root (boot the selected simulator first):

```sh
DEVICE="<booted simulator UDID>"
OUT="$(mktemp -d)"
xcodebuild build -project iosApp/Core5x5.xcodeproj -scheme Core5x5 \
  -configuration Release -destination "id=$DEVICE" -derivedDataPath "$OUT/app" \
  PRODUCT_BUNDLE_IDENTIFIER=com.hulkdx.core5x5.performance CODE_SIGNING_ALLOWED=NO
xcrun simctl install "$DEVICE" "$OUT/app/Build/Products/Release-iphonesimulator/Core5x5.app"
ruby performance-test/ios/create-project.rb "$OUT/Performance.xcodeproj"
xcodebuild test -project "$OUT/Performance.xcodeproj" -scheme Core5x5PerformanceTests \
  -configuration Release -destination "id=$DEVICE" -parallel-testing-enabled NO \
  -resultBundlePath "$OUT/HistorySwipe.xcresult" CODE_SIGNING_ALLOWED=NO
```

For a physical iPhone, use its Xcode device ID in the same build/test commands,
replace `CODE_SIGNING_ALLOWED=NO` with
`DEVELOPMENT_TEAM=<your team ID> -allowProvisioningUpdates` (automatic development
signing for the app and UI runner), and install the Release device build before
running the UI runner:

```sh
xcrun devicectl device install app --device "$DEVICE" \
  "$OUT/app/Build/Products/Release-iphoneos/Core5x5.app"
```

Open the resulting `.xcresult` in Xcode and inspect the application's native
hitch metrics. Confirm with Animation Hitches/Metal traces in Instruments if
the metric is missing or insensitive to Compose's rendering. Zero reported
hitches alone is not proof of perfect rendering.

## Comparing results

Record an initial baseline on each physical device before changing the animation.
Compare repeated runs of the same benchmark on that device, not absolute
Android versus iOS values. Native metrics are different on the two platforms.
The fixed observation window is intentional; this is a frame/hitch benchmark,
not a measurement of exact animation completion time. No arbitrary thresholds
or CI gates are added until a repeatable baseline is available. Tests are
opt-in and do not run on the release workflows.
