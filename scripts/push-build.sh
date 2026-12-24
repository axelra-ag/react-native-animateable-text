#!/bin/bash
# Builds the current commit and pushes what npm would publish (incl. lib/ and its types) to
# <branch>-build, so an app can install it without building anything:
#   "react-native-animateable-text": "github:axelra-ag/react-native-animateable-text#<branch>-build"
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

if [ -n "$(git status --porcelain)" ]; then
  echo "Commit your changes first: the build must match a commit." >&2
  exit 1
fi

BRANCH="$(git symbolic-ref --short HEAD)"
BUILD_BRANCH="$BRANCH-build"
SOURCE="$(git rev-parse --short HEAD)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

yarn prepare
npm pack --ignore-scripts --silent --pack-destination "$TMP" >/dev/null
tar -xzf "$TMP"/*.tgz -C "$TMP"

# Installing from git would run `prepare` and may add the dev dependencies.
node -e '
  const fs = require("fs");
  const pkg = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
  delete pkg.devDependencies;
  delete pkg.scripts;
  fs.writeFileSync(process.argv[1], JSON.stringify(pkg, null, 2) + "\n");
' "$TMP/package/package.json"
test -f "$TMP/package/$(node -p 'require("./package.json").types')"

# A separate index: the checkout and its staged files stay as they are.
export GIT_INDEX_FILE="$TMP/index"
GIT_DIR="$(git rev-parse --absolute-git-dir)"
git --git-dir="$GIT_DIR" --work-tree="$TMP/package" -C "$TMP/package" add --all --force .
TREE="$(git write-tree)"

PARENT=""
if git fetch --quiet origin "$BUILD_BRANCH" 2>/dev/null; then
  PARENT="$(git rev-parse FETCH_HEAD)"
  if [ "$(git rev-parse "$PARENT^{tree}")" = "$TREE" ]; then
    echo "$BUILD_BRANCH already has this build."
    exit 0
  fi
fi

COMMIT="$(git commit-tree "$TREE" ${PARENT:+-p "$PARENT"} -m "build: $BRANCH $SOURCE")"
git push --quiet origin "$COMMIT:refs/heads/$BUILD_BRANCH"
echo "Pushed $(git rev-parse --short "$COMMIT") to $BUILD_BRANCH (from $SOURCE)."
