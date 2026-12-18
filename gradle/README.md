# Gradle build for AOSP DocumentsUI

This directory supports the standalone Gradle (AGP) build of the DocumentsUI app
that ships in this tree. The AOSP Soong build (`Android.bp`) is **untouched** and
keeps working; `./gradlew` compiles the *same* `src/`, `res/`, `assets/`, and
`AndroidManifest.xml` without referencing any tree path at build time.

## Stack

* Gradle 9.4.1 (`./gradlew`, wrapper committed in `gradle/wrapper/`)
* Android Gradle Plugin 9.2.1 (`com.android.application` + `com.android.library`)
* AGP 9 **built-in Kotlin** — the `org.jetbrains.kotlin.android` plugin and KAPT
  are deliberately **not** applied (`agp version 9.2.1`, `kotlin-compiler-embeddable`
  2.2.10 are the only feedback loop; no kotlin plugin).

## Quick start

```bash
# 1. Set up the local writable SDK (hidden-API android.jar, build-tools 36.1.0)
bash gradle/setup-sdk.sh /path/to/a/read-only/android-sdk

# 2. Vendor the AOSP-pinned artifacts into libs/ (idempotent)
bash gradle/vendor-aosp-maven.sh

# 3. Build
./gradlew :assembleDebug
```

## The SDK problem: hidden APIs

DocumentsUI is a platform app (uses `system_current` APIs). The public SDK stubs
hide those classes, so the Gradle build compiles against a platform whose
`android.jar` is replaced by `libs/framework/android-hidden-api.jar` — the tree's
system stubs plus the full `resources.arsc` (identical bytes to the platform's
`android.jar`, see `gradle/setup-sdk.sh`).

* `compileSdk 36`, `targetSdk 33`, `minSdk 30` mirror the Soong module.
* The AOSP-pinned androidx prebuilts declare `minCompileSdk 37` in their AAR
  metadata. Soong compiles this app against them at API 36, so the Gradle-side
  gate is switched off with `android.experimental.disableCompileSdkChecks=true`
  in `gradle.properties` (no fake android-37 platform needed).
* `AndroidManifest.xml` on disk still carries `<uses-sdk>` for Soong. AGP 9
  rejects that, so `stripUsesSdkManifest` produces a copy without it and the
  `main` source set points its manifest at that copy.

## Conditional aconfig resources & manifest flags

* `res/flag(com.android.documentsui.flags.use_material3)/` is a Soong
  conditional overlay. `mergeFlagResources` flattens it into a single res tree
  that is registered as a generated res dir via
  `variant.sources.res.addGeneratedSourceDirectory`.
* `<activity>/<permission>` elements annotated with `aconfig:flag="..."` need
  the build-time flag values. AAPT2 gets them from
  `--feature-flags <spec>` (`aaptOptions.additionalParameters`), where the spec
  is read from `gradle/docsui-feature-flags.txt` — a copy of Soong's generated
  `aconfig-flags.txt`, so both builds agree on every value.

## Source-directory wiring (AGP 9 variant API)

AGP 9's built-in Kotlin/AIDL use flat source dirs, so `androidComponents.onVariants`
registers the shared `src/` tree for both:

```groovy
variant.sources.kotlin.addStaticSourceDirectory('src')
variant.sources.aidl?.addStaticSourceDirectory('src')  // + buildFeatures { aidl true }
```

## Dependencies — everything under libs/

`settings.gradle` prefers an in-repo maven repo (`libs/maven`), then
`google()` / `mavenCentral()`:

* **`libs/maven`** — AOSP-pinned androidx/material/legacy artifacts that Google
  Maven does not publish (Android-only alphas, the Material `-x` build, the
  discontinued `androidx.legacy:*`). Populated by `gradle/vendor-aosp-maven.sh`.
* **`libs/thirdparty`** — Soong-built jars for this app:
  * `commons-compress-aosp.jar` (AOSP's fork of upstream ~1.19; upstream 1.27.x
    is generic and would not compile `WriteableArchive`), plus `brotli-java.jar`
    and `xz-java.jar` codecs.
  * `docsui-glide-generated.jar` (pre-generated `GlideApp&Co`) and
    `glide-annotation.jar` (top-level annotations only, replacing KAPT).
* **`libs/`** — `baselib.aar`, `glide.aar`, `eventbus-3.0.0.jar`,
  `libs/framework/*` (`compileOnly` system support jars incl.
  `android-hidden-api.jar`).
* **`recyclerview_selection/`** — the in-tree fork of
  `androidx.recyclerview.selection` (adds `ItemDetails.SELECTION_HOTSPOT_*`),
  built as a Gradle submodule so its R class and resources are isolated.
* **Stable third-party** (guava, kotlin-stdlib, kotlinx-coroutines, jspecify,
  javax.annotation) — resolved from `google()`/`mavenCentral()`; these are not
  AOSP tree paths and match what Soong resolves.

## Verify

```bash
./gradlew :assembleDebug          # -> build/outputs/apk/debug/DocumentsUI-debug.apk
./gradlew clean :assembleDebug    # clean-from-scratch check
```

The Soong build is unaffected: `Android.bp`, `AndroidManifest.xml`, `res/`,
`src/` are never rewritten by the Gradle build (the stripped manifest and merged
res tree live under `build/`).
