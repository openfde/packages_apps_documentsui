#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Vendors the exact AOSP-pinned androidx / material / legacy library artifacts
# into the in-repo maven repository `libs/maven/`.
#
# WHY: DocumentsUI in this tree is built against AOSP's prebuilt androidx
# versions (several of them pre-release alphas / Material `-x` builds) and
# depends on APIs that only exist at those versions (e.g.
# WindowCompat.enableEdgeToEdge()).  Google Maven does not publish every one of
# them, so the ones that are missing there (the list below) are copied once
# from the AOSP SDK prebuilts into this standalone Gradle build.
#
# The Build.gradle declares these coordinates like any other dependency and
# settings.gradle points a `maven { url ... }` repository at libs/maven, so
# transitive resolution works normally.
#
# Run from the repo root:  bash gradle/vendor-aosp-maven.sh
# It is idempotent: rerunning only refreshes the listed coordinates.
# ----------------------------------------------------------------------------
set -euo pipefail

DST="$(cd "$(dirname "$0")/.." && pwd)/libs/maven"
AOSP_ROOT="${AOSP_ROOT:-/aosp1/xdq_ice/prebuilts}"

# Copy <artifact>-<version>.aar/.pom/.module from $srcDir into the standard
# maven layout under libs/maven (same group/subgroup/artifact/version path).
# $1 = absolute source directory that directly holds the <artifact>-<version>.* files
# $2 = relative destination path (e.g. androidx/recyclerview/recyclerview/1.5.0-alpha01)
vendor() {
  local src_dir="$1" rel="$2"
  local ver; ver="$(basename "$rel")"
  local art; art="$(basename "$(dirname "$rel")")"
  local dst_dir="$DST/$rel"
  mkdir -p "$dst_dir"
  for ext in aar pom module; do
    local f="$src_dir/$art-$ver.$ext"
    if [ -f "$f" ]; then
      cp -f "$f" "$dst_dir/"
      echo "vendored $rel/$art-$ver.$ext"
    else
      echo "MISSING $rel/$art-$ver.$ext  (source: $f)"
    fi
  done
}

M2="$AOSP_ROOT/sdk/current/androidx/m2repository/androidx"
LEGACY="$AOSP_ROOT/sdk/current/androidx-legacy/m2repository/androidx"
MATERIAL="$AOSP_ROOT/sdk/current/extras/material-design-x"

# ---- androidx artifacts not published on Google Maven -----------------------
vendor "$M2/recyclerview/recyclerview/1.5.0-alpha01"       androidx/recyclerview/recyclerview/1.5.0-alpha01
vendor "$M2/drawerlayout/drawerlayout/1.3.0-alpha01"        androidx/drawerlayout/drawerlayout/1.3.0-alpha01
vendor "$M2/asynclayoutinflater/asynclayoutinflater/1.1.0-alpha02" androidx/asynclayoutinflater/asynclayoutinflater/1.1.0-alpha02
vendor "$M2/cardview/cardview/1.1.0-alpha01"                androidx/cardview/cardview/1.1.0-alpha01
vendor "$M2/core/core-viewtree/1.1.0-alpha01"               androidx/core/core-viewtree/1.1.0-alpha01
vendor "$M2/cursoradapter/cursoradapter/1.1.0-alpha01"      androidx/cursoradapter/cursoradapter/1.1.0-alpha01
vendor "$M2/interpolator/interpolator/1.1.0-alpha01"        androidx/interpolator/interpolator/1.1.0-alpha01
vendor "$M2/media/media/1.7.0-alpha02"                      androidx/media/media/1.7.0-alpha02
vendor "$M2/profileinstaller/profileinstaller/1.5.0-alpha01" androidx/profileinstaller/profileinstaller/1.5.0-alpha01
vendor "$M2/viewpager/viewpager/1.1.0-alpha02"              androidx/viewpager/viewpager/1.1.0-alpha02
vendor "$M2/viewpager2/viewpager2/1.2.0-alpha01"            androidx/viewpager2/viewpager2/1.2.0-alpha01
vendor "$M2/arch/core/core-runtime/2.3.0-alpha01"           androidx/arch/core/core-runtime/2.3.0-alpha01
vendor "$M2/constraintlayout/constraintlayout/2.3.0-alpha01" androidx/constraintlayout/constraintlayout/2.3.0-alpha01
# constraintlayout-core is a plain jar artifact (not an aar).
vendor "$M2/constraintlayout/constraintlayout-core/1.2.0-alpha01" androidx/constraintlayout/constraintlayout-core/1.2.0-alpha01
mkdir -p "$DST/androidx/constraintlayout/constraintlayout-core/1.2.0-alpha01"
cp -f "$M2/constraintlayout/constraintlayout-core/1.2.0-alpha01/constraintlayout-core-1.2.0-alpha01.jar" \
      "$DST/androidx/constraintlayout/constraintlayout-core/1.2.0-alpha01/"

# ---- androidx-legacy (discontinued upstream; only in the AOSP prebuilts) ----
vendor "$LEGACY/legacy/legacy-support-v4/1.1.0-alpha01"        androidx/legacy/legacy-support-v4/1.1.0-alpha01
vendor "$LEGACY/legacy/legacy-support-v13/1.1.0-alpha01"       androidx/legacy/legacy-support-v13/1.1.0-alpha01
vendor "$LEGACY/legacy/legacy-support-core-ui/1.1.0-alpha01"   androidx/legacy/legacy-support-core-ui/1.1.0-alpha01
vendor "$LEGACY/legacy/legacy-support-core-utils/1.1.0-alpha01" androidx/legacy/legacy-support-core-utils/1.1.0-alpha01
vendor "$LEGACY/localbroadcastmanager/localbroadcastmanager/1.1.0-alpha02" androidx/localbroadcastmanager/localbroadcastmanager/1.1.0-alpha02

# ---- Material Design (AOSP `-x` build, not the public 1.13.x) ---------------
vendor "$MATERIAL/com/google/android/material/material/1.14.0-alpha99" com/google/android/material/material/1.14.0-alpha99

echo "Done. Artifacts vendored under $DST"

# ----------------------------------------------------------------------------
# Soong-built artifacts (commons-compress fork + brotli/xz codecs, aconfig
# feature flags).  These are copies of what Soong produces for this very app,
# placed under libs/ so the Gradle build is byte-identical to Soong and never
# needs an AOSP path at build time.
# ----------------------------------------------------------------------------
SOONG_OUT="${SOONG_OUT:-/aosp1/xdq_ice/out/soong}"
SRC_PKG="packages/apps/DocumentsUI"
THIRDPARTY="$(cd "$(dirname "$0")/.." && pwd)/libs/thirdparty"
mkdir -p "$THIRDPARTY"

intermediate() { # $1 <- ...path under $SOONG_OUT (with ../.intermediates/)
  local base="$SOONG_OUT/.intermediates/$1"
  local f="${base}/android_common/javac/$(basename "$base").jar"
  if [ ! -f "$f" ]; then
    echo "MISSING soong jar: $f (run the Soong build first)" >&2
    return 1
  fi
  echo "$f"
}

# commons-compress: the AOSP fork of upstream ~1.19 (non-generic
# ArchiveOutputStream).  Strip the bundled org/tukaani stub (the real codec
# lives in xz-java.jar) so AGP's duplicate-class check passes.
CC="$(intermediate "external/apache-commons-compress/apache-commons-compress")" \
  && TMP="$(mktemp -d)" \
  && ( cd "$TMP" && unzip -o -q "$CC" && rm -rf org/tukaani \
       && zip -q -r "$THIRDPARTY/commons-compress-aosp.jar" . ) \
  && rm -rf "$TMP"
echo "vendored libs/thirdparty/commons-compress-aosp.jar (from $CC)"

for M in brotli-java xz-java; do
  J="$(intermediate "external/$M/$M")" \
    && cp -f "$J" "$THIRDPARTY/$M.jar"
  echo "vendored libs/thirdparty/$M.jar"
done

# Feature flags file consumed by AAPT2 via --feature-flags (see build.gradle).
SRCFF="$(find "$SOONG_OUT/.intermediates/$SRC_PKG/docsui-flags-aconfig" \
           -name aconfig-flags.txt | head -1)"
if [ -n "$SRCFF" ]; then
  cp -f "$SRCFF" "$(cd "$(dirname "$0")/.." && pwd)/gradle/docsui-feature-flags.txt"
  echo "vendored gradle/docsui-feature-flags.txt (from $SRCFF)"
else
  echo "MISSING docsui aconfig-flags.txt (run the Soong build first)" >&2
fi

echo "All AOSP-pinned artifacts vendored."
