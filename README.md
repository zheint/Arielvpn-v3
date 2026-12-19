# Arielvpn-v3 (sing-box Android app)

Minimal Android client for the Arielvpn-v3 voucher service: enter a
voucher code once, then one big Connect button. The app fetches a
sing-box JSON config from the owner's backend and runs the embedded
sing-box core (libbox v1.14.10) through an Android `VpnService` TUN.
Node selection (best-ping Auto urltest), direct rules
(YouTube/TikTok/Telegram/Myanmar) and IPv4-only behaviour all live in
the server-supplied config - there is no profile/import/server-list/
settings UI in the app.

- Package: `top.cloudgateapp.arielvpn3`
- Version: 1.0.0 (versionCode 100), minSdk 24, targetSdk/compileSdk 36
- UI: single Activity, plain Views, Burmese throughout
- Backend: `https://v3.cloudgateapp.top` (primary),
  `https://api3.cloudgateapp.top` (fallback)
  - `POST /api/login {voucher, device_id, app_version}`
  - `POST /api/status {token, device_id}` on launch (48h offline grace)
  - `POST /api/singbox {token, device_id}` fresh on every Connect;
    cached config is used with a notice if the fetch fails

## Architecture

| File | Role |
|---|---|
| `MainActivity.kt` | Burmese login + one-button home UI, VPN consent, connect flow |
| `Api.kt` | HttpURLConnection + org.json client, primary/fallback domains |
| `Store.kt` | SharedPreferences session + cached `config.json` file |
| `DeviceId.kt` | Stable device id = SHA-256 of Android Keystore EC public key (fallback: stored UUID) |
| `ArielVpnService.kt` | VpnService + foreground notification; `Libbox.setup` -> `CommandServer` -> `startOrReloadService(configJson, OverrideOptions())`; `openTun` builds the TUN; handles `onRevoke` |
| `Platform.kt` | `PlatformInterface` implementation (protect(fd), default-interface monitor, interface enumeration, local DNS transport, connection owner, notifications; shell/SSH/bridge deliberately refused) |

The platform layer follows the behaviour of SFA's `bg/` layer
(sing-box-for-android) for the matching core version - that layer is
where silent zero-traffic failures live (`protect(fd)`, default
interface reporting, TUN construction), so it is kept close to the
proven upstream behaviour while profile/UI/settings dependencies are
dropped.

## Build (GitHub Actions only)

Push to `main` or run the **Build Arielvpn-v3** workflow manually.
It produces three artifacts:

- `Arielvpn-v3-arm64.apk` - push this one to customers (~35 MB expected)
- `Arielvpn-v3-universal.apk` - all ABIs, safety net for old phones
- `Arielvpn-v3.aab` - Google Play bundle (built in a second Gradle
  invocation with `-PdisableSplits`, because ABI splits must be off
  for bundles)

Toolchain is pinned: JDK 17, Gradle 8.13, AGP 8.13.0, Kotlin 2.2.20,
compile/target SDK 36. No `gradle-wrapper.jar` is committed (it cannot
be generated without running Gradle), so CI installs Gradle 8.13 via
`gradle/actions/setup-gradle` and runs `gradle` directly;
`gradle/wrapper/gradle-wrapper.properties` records the same version
for local Android Studio use (Studio will offer to create the wrapper).

Dependencies are minimal: `androidx.core:core-ktx:1.17.0` and the
prebuilt core `com.github.singbox-android:libbox:1.14.10` (JitPack).

### Supply chain note (libbox AAR)

Official sing-box releases do not publish a standalone `libbox.aar`;
the coordinate above is a community mirror
(github.com/singbox-android/libbox) that tracks upstream releases
version-for-version. The workflow prints the resolved AAR's SHA-256
and a `javap` dump of the libbox API on every run - record the hash
from the first good run and compare on future runs. Fallbacks if
JitPack resolution ever fails: (1) download `libbox.aar` from the
mirror's GitHub Release in the workflow and depend on
`files("libs/libbox.aar")`; (2) build the AAR in CI from
SagerNet/sing-box tag `v1.14.10` (Go + NDK r28 + gomobile - slow and
failure-prone, last resort).

## Signing

CI builds are **debug-signed** (`signingConfig = debug`) so the APKs
are directly installable for testing. Tradeoffs:

- An update only installs over an existing install if both are signed
  with the same key. Before customer release, re-sign the APKs with
  the owner's release key (same flow as Arielvpn-v2), and keep using
  that key for every later direct-APK update.
- The CI **AAB is debug-signed and is NOT submittable to Google Play.**
  For Play, the bundle must be signed with the Play **upload key**
  (Play App Signing then re-signs with the app signing key Google
  holds). The upload key can be the owner's existing release key or a
  new key created for Play; either way it must be provided to CI via
  GitHub Actions secrets (keystore base64 + passwords) in a later
  step - never commit a keystore to the repo. Nothing has been
  submitted to Play yet.

## Google Play notes (later option; $25 developer account already paid)

- targetSdk 36 already meets the Play requirement for new apps
  (Android 16 / API 36 required since 31 Aug 2026).
- Personal developer account: **closed testing with 12 testers is
  required** before production access (owner confirmed 2026-12-19).
  Plan tester recruitment early; production access also needs the
  closed test to run for the required period.
- A privacy policy URL is required for submission - **TODO** for
  owner/parent: publish a short privacy policy page (see Data Safety
  below for the content) and put its URL in Play Console.
- VpnService declaration (Play Console): the VPN is the app's core
  functionality (user-activated tunnel to the owner's servers for
  accessing blocked services); it starts only after the Android system
  VPN consent dialog and an explicit Connect tap; it does not
  intercept traffic for ads/analytics, does not sell or share traffic
  data, and shows a persistent foreground notification while active.
- 16 KB page-size native-library alignment becomes a Play requirement
  for updates from Feb 2027 - verify libbox `.so` alignment before then.

## Privacy / Data Safety

- No analytics, no ads, no third-party trackers or SDKs.
- Data sent to the owner's backend only: the voucher code (at login),
  a device-id hash (SHA-256 of a keystore public key - not a hardware
  identifier), the app version, and the session token. This is used
  solely to authenticate the subscription and bind it to one device.
- VPN traffic is tunnelled to the owner's servers as the core function
  of the app; the app itself does not log, inspect or share traffic
  content or destinations, and contains no traffic-logging code.
- The sing-box config (which contains node credentials) is stored only
  in app-private storage, fetched over HTTPS, and never logged.

## Licence

GPL-3.0 (see `LICENSE`). The embedded sing-box core and the SFA
platform-layer reference are GPL-3.0-or-later by SagerNet /
nekohasekai with an additional term: derivative works may not use
the sing-box/SFA name or imply association without prior consent.
This app uses its own name/icon/package. Corresponding source of
this app must be made available to recipients.

Launcher icons are stored base64 in `tools/icons.b64`; run
`python3 tools/decode-icons.py` before a local build (CI does this automatically).
