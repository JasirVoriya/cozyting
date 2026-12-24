#!/usr/bin/env bash
# Build L1 Rust static library, assemble CozyTingCore.xcframework,
# run SwiftPM tests, and build the native macOS shell via XcodeGen + xcodebuild.
# Usage: ./scripts/build-macos.sh [--universal] [--version 0.9.15]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT/apple/Frameworks"
XCFRAMEWORK="$OUT_DIR/CozyTingCore.xcframework"
TARGET_DIR="${CARGO_TARGET_DIR:-$ROOT/target}"

UNIVERSAL=false
VERSION_NUM=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --universal)
      UNIVERSAL=true
      shift
      ;;
    --version)
      if [[ $# -lt 2 || -z "${2:-}" ]]; then
        echo "Missing value for --version" >&2
        exit 1
      fi
      VERSION_NUM="${2#[vV]}"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--universal] [--version X.Y.Z]"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      echo "Usage: $0 [--universal] [--version X.Y.Z]" >&2
      exit 1
      ;;
  esac
done

# Honor caller SDKROOT if already set; otherwise resolve portably via xcrun.
if [ -z "${SDKROOT:-}" ]; then
  SDKROOT="$(xcrun -sdk macosx --show-sdk-path)"
  export SDKROOT
fi

INSTALLED_TARGETS="$(rustup target list --installed)"
check_rust_target() {
  local target="$1"
  if ! printf '%s\n' "$INSTALLED_TARGETS" | awk -v t="$target" '$0 == t { found = 1 } END { exit !found }'; then
    echo "Missing Rust target: $target" >&2
    echo "Run: rustup target add $target" >&2
    exit 1
  fi
}

check_rust_target "aarch64-apple-darwin"
if [ "$UNIVERSAL" = true ]; then
  check_rust_target "x86_64-apple-darwin"
fi

cd "$ROOT"

echo "==> Running cargo test --workspace..."
CARGO_TARGET_DIR="$TARGET_DIR" cargo test --workspace

echo "==> Checking C11 header core/include/cozyting_core.h..."
clang -std=c11 -Wall -Wextra -Werror -fsyntax-only "$ROOT/core/include/cozyting_core.h"

echo "==> Building cozyting-core staticlib for aarch64-apple-darwin..."
CARGO_TARGET_DIR="$TARGET_DIR" cargo build --release -p cozyting-core --lib --target aarch64-apple-darwin
ARM64_LIB="$TARGET_DIR/aarch64-apple-darwin/release/libcozyting_core.a"

LIB_FOR_XCFRAMEWORK="$ARM64_LIB"
if [ "$UNIVERSAL" = true ]; then
  echo "==> Building cozyting-core staticlib for x86_64-apple-darwin..."
  CARGO_TARGET_DIR="$TARGET_DIR" cargo build --release -p cozyting-core --lib --target x86_64-apple-darwin
  X64_LIB="$TARGET_DIR/x86_64-apple-darwin/release/libcozyting_core.a"
  UNIVERSAL_DIR="$TARGET_DIR/universal-apple-darwin/release"
  mkdir -p "$UNIVERSAL_DIR"
  LIB_FOR_XCFRAMEWORK="$UNIVERSAL_DIR/libcozyting_core.a"
  echo "==> Creating universal staticlib via lipo..."
  lipo -create "$ARM64_LIB" "$X64_LIB" -output "$LIB_FOR_XCFRAMEWORK"
fi

echo "==> Assembling $XCFRAMEWORK..."
mkdir -p "$OUT_DIR"
rm -rf "$XCFRAMEWORK"
xcodebuild -create-xcframework \
  -library "$LIB_FOR_XCFRAMEWORK" \
  -headers "$ROOT/core/include" \
  -output "$XCFRAMEWORK"

echo "==> Running swift test in apple/CozyTingShared..."
swift test --package-path "$ROOT/apple/CozyTingShared"

if ! command -v xcodegen >/dev/null 2>&1; then
  echo "Missing xcodegen. Install via: brew install xcodegen" >&2
  exit 1
fi

echo "==> Generating apple/macOS/CozyTingMac.xcodeproj via xcodegen..."
xcodegen generate --spec "$ROOT/apple/macOS/project.yml" --project "$ROOT/apple/macOS"

echo "==> Building CozyTingMac (Release)..."
XCODEBUILD_ARGS=(
  -project "$ROOT/apple/macOS/CozyTingMac.xcodeproj"
  -scheme CozyTingMac
  -configuration Release
  -derivedDataPath "$ROOT/apple/macOS/DerivedData"
  CODE_SIGN_IDENTITY="-"
  CODE_SIGNING_ALLOWED=YES
)
if [ -n "$VERSION_NUM" ]; then
  echo "==> Injecting MARKETING_VERSION=${VERSION_NUM}..."
  XCODEBUILD_ARGS+=("MARKETING_VERSION=${VERSION_NUM}")
fi
xcodebuild "${XCODEBUILD_ARGS[@]}" build

APP_BUNDLE="$ROOT/apple/macOS/DerivedData/Build/Products/Release/CozyTingMac.app"
CODESIGN_IDENTITY="${MACOS_CODESIGN_IDENTITY:-}"
if [ -n "$CODESIGN_IDENTITY" ] && [ "$CODESIGN_IDENTITY" != "-" ]; then
  echo "==> Re-signing CozyTingMac.app with MACOS_CODESIGN_IDENTITY..."
  codesign --force --deep \
    --sign "$CODESIGN_IDENTITY" \
    --entitlements "$ROOT/apple/macOS/Resources/CozyTingMac.entitlements" \
    --timestamp=none \
    "$APP_BUNDLE"
  codesign --verify --deep --strict "$APP_BUNDLE"
fi

echo "==> macOS build and tests passed."
