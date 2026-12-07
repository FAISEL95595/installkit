# InstallKit

An Android library that installs apps from any common package format, through whichever install method the device allows.

- **Formats:** APK, APKS (SAI and bundletool output), XAPK (with OBB files), APKM, any ZIP of split APKs, or a list of split files.
- **Methods:** the normal system installer, silent updates (Android 12+), device owner / profile owner, system apps (`INSTALL_PACKAGES`), root, Shizuku / Sui, Dhizuku.
- **One API** for all of them: inspect a package, install it, add splits to an installed app, uninstall.

## Modules

| Artifact | What it adds | Min SDK |
|---|---|---|
| `core` | Formats, split selection, checks, normal / silent update / device owner / system install | 21 |
| `privileged` | Shared hidden-API session layer used by `shizuku` and `dhizuku` (pulled in automatically) | 21 |
| `root` | Root through [libsu](https://github.com/topjohnwu/libsu) | 21 |
| `shizuku` | [Shizuku](https://github.com/RikkaApps/Shizuku) and Sui | 24 |
| `dhizuku` | [Dhizuku](https://github.com/iamr0s/Dhizuku) (shared device owner) | 23 |

## Setup

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.FAISEL95595.installkit:core:0.1.0")
    implementation("com.github.FAISEL95595.installkit:root:0.1.0")     // optional
    implementation("com.github.FAISEL95595.installkit:shizuku:0.1.0")  // optional
    implementation("com.github.FAISEL95595.installkit:dhizuku:0.1.0")  // optional
}
```

## Quick start

```kotlin
val kit = InstallKit(context, RootBackend(), ShizukuBackend(), DhizukuBackend())

val details = kit.inspect(InstallSource.of(uri))
// details.packageName, versionCode, label, signers, splits (with the ones that will be installed), problems

val result = kit.install(InstallSource.of(uri)) {
    method = Method.AUTO
    expectedSha256 = "…"                       // optional, whole file
    expectedSigners = setOf("…")               // optional, SHA-256 of the signing certificate
    packageSource = PackageSourceType.STORE    // Android 13+, see below
    onProgress = { p -> /* p.stage, p.fraction */ }
}

when (result) {
    is InstallResult.Success -> result.packageName
    is InstallResult.Failure -> result.error   // InstallError enum + system message
}

kit.uninstall("com.example.app")
kit.addSplits("com.example.app", InstallSource.of(languageSplitUri))   // installs every split given, unless splits = ... says otherwise
```

Every call is a `suspend` function and runs its work on `Dispatchers.IO`.

## Install methods

`Method.AUTO` picks the first one that is available **without asking the user**:

| Order | Method | Silent | Needs |
|---|---|---|---|
| 1 | `SYSTEM` | yes | `android.permission.INSTALL_PACKAGES` granted (privileged / platform-signed app) |
| 2 | `DEVICE_OWNER` | yes | the app is device owner or profile owner |
| 3 | `ROOT` | yes | `root` module, root already granted to the app |
| 4 | `SHIZUKU` | yes | `shizuku` module, Shizuku or Sui running and permission granted |
| 5 | `DHIZUKU` | yes | `dhizuku` module, Dhizuku is device owner and permission granted |
| 6 | `NORMAL` | updates only (12+) | "Install unknown apps" allowed for the app |

- `kit.prepare(Method.ROOT)` (or `SHIZUKU`, `DHIZUKU`) asks for access once: the root prompt, or the Shizuku / Dhizuku permission dialog. Call it from a screen, then `AUTO` will use that method.
- Choosing a method explicitly (`method = Method.SHIZUKU`) asks for access if needed, and fails with `METHOD_UNAVAILABLE` if it cannot be used.
- `kit.capabilities()` reports what is available right now.

### Normal installs and silent updates

`NORMAL` uses a regular `PackageInstaller` session. On Android 12+ every session asks for `USER_ACTION_NOT_REQUIRED`, so **updates of apps this app installed** go through without a prompt when Android allows it (the app is the installer of record and the updated app targets a recent SDK). The library declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION` for this. Android allows one silent update of the same app by the same installer every 30 seconds; a second update inside that window asks the user.

When Android does ask the user:
- if the app is in the foreground, the system confirmation screen is opened;
- otherwise a notification is posted ("Confirm installation"), and tapping it opens that screen. On Android 13+ the app needs `POST_NOTIFICATIONS` granted for the notification to show;
- or pass `userActionHandler = { intent -> … }` to launch the confirmation yourself.

### Root, Shizuku, Dhizuku

- Shizuku and Dhizuku run the **same** `PackageInstaller` session code as a normal install, through a privileged binder, so results are structured in the same way.
- Root runs a `pm install-create` / `install-write` / `install-commit` session in a libsu root shell, with this app as the installer of record. Every step is checked, a failed write abandons the session, and `INSTALL_FAILED_*` codes are mapped to the same `InstallError` values. Split files are staged in the app's cache for the root shell to read.
- Shizuku sessions run as the shell user (or as root when Shizuku runs as root). The Shizuku provider is added to your manifest by the module.
- Dhizuku sessions run as the device owner app that Dhizuku provides.
- `allowDowngrade`, `allowTestOnly` and `bypassLowTargetSdkBlock` (Android 14+) only work with root and Shizuku. Android may still refuse a downgrade of a non-debuggable app on production builds.

## Formats and split selection

The format is detected from the content, not the file name.

| Format | Handling |
|---|---|
| APK | installed as is |
| APKS (SAI), APKM, ZIP | every `.apk` inside; all must be the same package |
| APKS from bundletool | `splits/` only (or `universal.apk`); `standalones/` are ignored |
| XAPK | `manifest.json` `split_apks`; OBB files are copied **after** a successful install, only to `Android/obb/<package>/main\|patch.<n>.<package>.obb` |

`SplitSelection.Auto()` (default) installs the base, all feature splits, and for each of them the best ABI, the closest screen density and the device languages. `SplitSelection.Auto(Languages.ALL)`, `SplitSelection.All` and `SplitSelection.Only(names)` change that. Files are streamed from the archive into the session; nothing is extracted twice.

OBB copy needs `WRITE_EXTERNAL_STORAGE` granted on Android 10 and below, and "Install unknown apps" allowed on Android 13+. On Android 11 and 12 Android may refuse installer apps write access to another app's OBB folder; with the `root` method the files are then copied through the root shell. If the copy still fails the result is `OBB_COPY_FAILED` with `installed = true`, so the app is installed and only the OBB is missing.

## Results

`InstallResult.Failure.error` is one of `InstallError`: `CANCELLED`, `BLOCKED`, `CONFLICT`, `INCOMPATIBLE`, `INVALID`, `STORAGE`, `VERSION_DOWNGRADE`, `SIGNATURE_MISMATCH`, `UNSUPPORTED_FORMAT`, `MULTIPLE_PACKAGES`, `NO_MATCHING_ABI`, `SDK_TOO_LOW`, `HASH_MISMATCH`, `SIGNER_NOT_EXPECTED`, `METHOD_UNAVAILABLE`, `SYSTEM_APP_PROTECTED`, `NOT_INSTALLED`, `OBB_COPY_FAILED`, `IO`, `UNKNOWN`. `message` carries the system text and `systemStatus` the `PackageInstaller` status.

Each request waits for its own session result. If the app process dies while waiting, the result still arrives; read it later with `InstallKit.takeOrphanResults(context)`.

## Safety defaults

- `uninstall` refuses system apps unless `allowSystemApp = true`. Removing or disabling system components can leave a device unable to boot.
- `expectedSha256` / `expectedSigners` are checked before anything is written to the system.
- OBB paths from archives are validated; anything outside the package's own OBB folder is rejected.

## Permissions added to your manifest

`REQUEST_INSTALL_PACKAGES`, `REQUEST_DELETE_PACKAGES`, `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, `ENFORCE_UPDATE_OWNERSHIP`, `POST_NOTIFICATIONS`. Remove any of them with `tools:node="remove"` if you do not need it. To read the installed version of other apps on Android 11+, your app needs package visibility (`QUERY_ALL_PACKAGES` or `<queries>`).

## Tested

Every release runs 37 end-to-end checks per Android version on clean emulators (Android 9 to 15): normal install with the system dialog, silent update, downgrade and signature-mismatch refusals, SHA-256 and signer checks, XAPK with OBB, bundletool APKS, adding a split, the system-app guard, uninstall, the background notification, and install / update / uninstall through root, Shizuku, device owner and Dhizuku.

| Android | 9 | 10 | 11 | 12 | 13 | 14 | 15 |
|---|---|---|---|---|---|---|---|
| Passed | 37/37 | 37/37 | 35/37 | 35/37 | 37/37 | 37/37 | 37/37 |

The four misses on 11 and 12 are the OBB limitation described above (normal and device-owner methods; root copies the OBB). Android 16 and 17 are not covered by the emulator run yet.

Behaviour found while testing, handled by the library:
- Android 9 does not fill `signingInfo` for archive files; signers are read through the older API there.
- Android 12 fails to add a split to an installed app when the user has to confirm (`Failed to link base.apk`). On Android 12, `addSplits` therefore reinstalls the installed files together with the new split.
- Android allows one silent update per app and installer every 30 seconds.

## Sample app

`sample/` shows every method: pick a file, see what will be installed, install, uninstall, request root / Shizuku / Dhizuku access.

## Credits

- Ideas from studying [VInstall](https://github.com/vinstall/VInstall) (GPL-3.0). No code was copied.
- [Shizuku-API](https://github.com/RikkaApps/Shizuku-API) (MIT), [Dhizuku-API](https://github.com/iamr0s/Dhizuku-API) (MIT), [libsu](https://github.com/topjohnwu/libsu) (Apache-2.0), [HiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) (Apache-2.0).

## License

Apache-2.0, see [LICENSE](LICENSE).
