#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Sets up a local, writable Android SDK that the Gradle build can use.
#
# Why a custom SDK at all?
#   DocumentsUI is a platform app: it compiles against *system* (hidden) APIs
#   that the public android.jar does not expose.  We therefore build against a
#   platform whose android.jar is replaced by the vendored
#   `libs/framework/android-hidden-api.jar` (system stubs + full resources.arsc,
#   identical bytes to the platform's android.jar).  The compileSdk stays at
#   API 36, matching the tree.
#
# The script copies the 36.1.0 build-tools / platform-tools and a base
# android-36 platform from a source SDK into a writable location, then swaps in
# the hidden-API android.jar.  It also writes local.properties so Gradle finds
# the SDK without any AOSP-relative path.
#
# Usage:  bash gradle/setup-sdk.sh [SDK_SRC]
#   SDK_SRC : optional. A read-only Android SDK to copy base components from.
#             Defaults to $ANDROID_SDK_ROOT, then the tree-offline fallback
#             below.  If the platform/build-tools cannot be sourced, the script
#             still creates the platform (from the vendored jar) and prints a
#             warning to install build-tools 36.1.0 manually.
# ----------------------------------------------------------------------------
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${SDK_DIR:-$HOME/android_sdk}"
PLATFORM_REL="platforms/android-36"

SRC_SDK="${1:-}"
if [ -z "$SRC_SDK" ]; then SRC_SDK="${ANDROID_SDK_ROOT:-}"; fi

mkdir -p "$SDK/platforms" "$SDK/licenses"

# --- always provision the hidden-API platform -------------------------------
mkdir -p "$SDK/$PLATFORM_REL"
cp -f "$REPO/libs/framework/android-hidden-api.jar" "$SDK/$PLATFORM_REL/android.jar"
cat > "$SDK/$PLATFORM_REL/source.properties" <<'EOF'
Pkg.Desc=Android SDK Platform 36 (hidden-API)
Pkg.Revision=1
Platform-Version=36
Platform-API-Level=36
AndroidVersion.ApiLevel=36
Layoutlib.Api=36
Layoutlib.Revision=1
EOF

# --- optionally copy build-tools / platform-tools + base platform -----------
if [ -n "$SRC_SDK" ] && [ -d "$SRC_SDK" ]; then
    echo "Sourcing SDK components from $SRC_SDK"
    if [ -d "$SRC_SDK/build-tools/36.1.0" ]; then
        mkdir -p "$SDK/build-tools"
        cp -rf "$SRC_SDK/build-tools/36.1.0" "$SDK/build-tools/36.1.0"
    fi
    if [ -d "$SRC_SDK/platform-tools" ]; then
        cp -rf "$SRC_SDK/platform-tools" "$SDK/platform-tools"
    fi
    if [ -d "$SRC_SDK/licenses" ]; then
        cp -rf "$SRC_SDK/licenses/." "$SDK/licenses/"
    fi
    # Base platform payload (everything but android.jar, which we override).
    if [ -d "$SRC_SDK/$PLATFORM_REL" ]; then
        cp -rf "$SRC_SDK/$PLATFORM_REL/." "$SDK/$PLATFORM_REL/"
        rm -f "$SDK/$PLATFORM_REL/android.jar"
        cp -f "$REPO/libs/framework/android-hidden-api.jar" "$SDK/$PLATFORM_REL/android.jar"
    fi
else
    echo "WARNING: no source SDK given; platform created but build-tools/" \
         "platform-tools must be installed into $SDK manually."
fi

# --- point Gradle at the SDK -------------------------------------------------
awk -v sdk="$SDK" 'BEGIN{skip=0} /^sdk\.dir=/{skip=1} {if(!skip)print} END{}' \
    "$REPO/local.properties" > /dev/null 2>&1 || true
printf '## This file must *NOT* be checked into Version Control Systems.\n## Points Gradle/AGP at the local Android SDK that carries the hidden-API\n## android.jar (see gradle/setup-sdk.sh and gradle/README.md).\nsdk.dir=%s\n' \
    "$SDK" > "$REPO/local.properties"

echo "SDK ready at $SDK (compileSdk 36, hidden-API android.jar)."
