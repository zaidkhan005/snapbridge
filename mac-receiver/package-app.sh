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
