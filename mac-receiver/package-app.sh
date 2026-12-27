#!/bin/bash
# Build SnapBridgeMac and pack it as SnapBridge.app.
# Double-click SnapBridge.app to start the receiver without Terminal.
set -euo pipefail

cd "$(dirname "$0")"

APP_NAME="SnapBridge"
EXECUTABLE="SnapBridgeMac"
APP_DIR="$(pwd)/${APP_NAME}.app"
CONTENTS="${APP_DIR}/Contents"
BIN_PATH=".build/release/${EXECUTABLE}"

echo "Building the release binary..."
swift build -c release

if [ ! -x "${BIN_PATH}" ]; then
  echo "Error: the build finished, but ${BIN_PATH} was not found." >&2
  exit 1
fi

echo "Packing ${APP_NAME}.app..."
rm -rf "${APP_DIR}"
mkdir -p "${CONTENTS}/MacOS" "${CONTENTS}/Resources"
cp "${BIN_PATH}" "${CONTENTS}/MacOS/${EXECUTABLE}"
cp "Sources/Info.plist" "${CONTENTS}/Info.plist"
printf 'APPL????' > "${CONTENTS}/PkgInfo"

# Build the .icns from the PNG logo with the macOS tools.
ICONSET="$(mktemp -d)/AppIcon.iconset"
mkdir -p "${ICONSET}"
for spec in "16 icon_16x16" "32 icon_16x16@2x" "32 icon_32x32" "64 icon_32x32@2x" "128 icon_128x128" "256 icon_128x128@2x" "256 icon_256x256" "512 icon_256x256@2x" "512 icon_512x512" "1024 icon_512x512@2x"; do
  set -- ${spec}
  sips -z "$1" "$1" Resources/AppIcon.png --out "${ICONSET}/$2.png" >/dev/null
 done
iconutil -c icns "${ICONSET}" -o "${CONTENTS}/Resources/AppIcon.icns"
rm -rf "$(dirname "${ICONSET}")"

# Ad-hoc signature (no Apple Developer account needed).
# macOS ties the Local Network permission to the signature, so it stays allowed after a rebuild.
if command -v codesign >/dev/null 2>&1; then
  if ! codesign --force --sign - "${APP_DIR}"; then
    echo "Warning: ad-hoc signing failed. The app can still run."
  fi
fi

echo "Done: ${APP_DIR}"
echo "Start it with: open \"${APP_DIR}\""
echo "Or double-click ${APP_NAME}.app in Finder."
