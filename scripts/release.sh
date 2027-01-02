#!/usr/bin/env bash
# 1-command PAILA release & stable promotion helper.
# Usage:
#   ./scripts/release.sh                 # Auto-tag v0.1.<commit-count>, promote origin/stable, push both
#   ./scripts/release.sh v0.2.0          # Use explicit semver tag
#   ./scripts/release.sh --dry-run       # Preview without tagging, pushing, or calling gh/network
#   ./scripts/release.sh --skip-tests    # Skip local node --test run (never skips CI check)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

DRY_RUN=0
SKIP_TESTS=0
EXPLICIT_TAG=""

for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --skip-tests) SKIP_TESTS=1 ;;
    -h|--help)
      sed -n '2,7p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    v*)
      EXPLICIT_TAG="$arg"
      ;;
    *)
      echo "Unknown argument: $arg" >&2
      echo "Usage: $0 [vX.Y.Z] [--dry-run] [--skip-tests]" >&2
      exit 2
      ;;
  esac
done

CURRENT_BRANCH="$(git rev-parse --abbrev-ref HEAD)"
if [ "$CURRENT_BRANCH" != "main" ]; then
  echo "Error: releases must be cut from 'main' (currently on '$CURRENT_BRANCH')." >&2
  exit 1
fi

if [ -n "$(git status --porcelain)" ]; then
  echo "Error: working tree is not clean. Commit or stash changes first." >&2
  git status -s >&2
  exit 1
fi

FULL_SHA="$(git rev-parse HEAD)"
COMMIT_SHA="$(git rev-parse --short HEAD)"
COMMIT_COUNT="$(git rev-list --count HEAD)"
TAG="${EXPLICIT_TAG:-v0.1.${COMMIT_COUNT}}"

if ! [[ "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$ ]]; then
  echo "Error: invalid release tag '$TAG' (expected vX.Y.Z)." >&2
  exit 1
fi

if git rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then
  echo "Error: tag '$TAG' already exists locally." >&2
  exit 1
fi

if [ "$DRY_RUN" -eq 1 ]; then
  if [ "$SKIP_TESTS" -eq 0 ]; then
    echo "[release] Running Node test suite..."
    npm test
  fi
  if [ -f "scripts/check-compat.mjs" ] && [ -f "compat.json" ]; then
    echo "[release] Running local compatibility check..."
    node scripts/check-compat.mjs --stable-ref origin/stable
  fi
  echo "[release] Preparing release $TAG at main ($COMMIT_SHA)"
  echo "[release] DRY-RUN — would execute:"
  echo "  git fetch --quiet origin main --tags"
  echo "  node scripts/check-compat.mjs --stable-ref origin/stable"
  echo "  gh run list --workflow ci.yml --commit \"$FULL_SHA\" --event push --json databaseId,conclusion"
  echo "  git tag -a \"$TAG\" -m \"PAILA release $TAG ($COMMIT_SHA)\""
  echo "  git push --atomic origin \"HEAD:refs/heads/stable\" \"refs/tags/$TAG\""
  echo "  gh release create \"$TAG\" ... --verify-tag --latest=false"
else
  if ! command -v gh >/dev/null 2>&1; then
    echo "Error: 'gh' CLI is required to verify CI status and publish release assets." >&2
    exit 1
  fi

  echo "[release] Fetching origin/main, origin/stable, and tags..."
  git fetch --quiet --force origin main --tags
  git fetch --quiet origin "+refs/heads/stable:refs/remotes/origin/stable" 2>/dev/null || true

  ORIGIN_MAIN_SHA="$(git rev-parse origin/main)"
  if [ "$FULL_SHA" != "$ORIGIN_MAIN_SHA" ]; then
    echo "Error: HEAD ($FULL_SHA) does not match origin/main ($ORIGIN_MAIN_SHA)." >&2
    exit 1
  fi

  echo "[release] Checking API compatibility..."
  node scripts/check-compat.mjs --stable-ref origin/stable

  if git rev-parse -q --verify refs/remotes/origin/stable >/dev/null; then
    if ! git merge-base --is-ancestor origin/stable HEAD; then
      echo "Error: origin/stable is not an ancestor of HEAD; fast-forward promotion is impossible." >&2
      exit 1
    fi
  fi

  echo "[release] Verifying successful ci.yml push run for $COMMIT_SHA..."
  RUN_JSON="$(gh run list --workflow ci.yml --commit "$FULL_SHA" --event push --json databaseId,conclusion)"
  RUN_ID="$(node -e '
    const runs = JSON.parse(process.argv[1] || "[]");
    const ok = runs.find((r) => r && r.conclusion === "success" && r.databaseId);
    if (!ok) process.exit(1);
    console.log(ok.databaseId);
  ' "$RUN_JSON" 2>/dev/null || true)"

  if [ -z "$RUN_ID" ]; then
    echo "Error: no successful ci.yml push workflow run found for exact commit $FULL_SHA." >&2
    exit 1
  fi

  if [ "$SKIP_TESTS" -eq 0 ]; then
    echo "[release] Running Node test suite..."
    npm test
  fi

  echo "[release] Preparing release $TAG at main ($COMMIT_SHA)"
  git tag -a "$TAG" -m "PAILA release $TAG ($COMMIT_SHA)"
  if ! git push --atomic origin "HEAD:refs/heads/stable" "refs/tags/$TAG"; then
    echo "Error: atomic push failed; removing local tag $TAG." >&2
    git tag -d "$TAG" >/dev/null 2>&1 || true
    exit 1
  fi
  echo "[release] Promoted origin/stable -> $COMMIT_SHA and pushed $TAG"

  WORK_DIR="$(mktemp -d)"
  cleanup_work() {
    rm -rf "$WORK_DIR"
  }
  trap cleanup_work EXIT

  publish_release() {
    gh run download "$RUN_ID" --dir "$WORK_DIR/artifacts" \
      -n paila-bridge-release-apk \
      -n paila-tolino-reader-debug-apk \
      -n paila-bergretter-debug-apk
    local release_apk="$WORK_DIR/artifacts/paila-bridge-release-apk/app-release.apk"
    local tolino_apk="$WORK_DIR/artifacts/paila-tolino-reader-debug-apk/tolino-reader-debug.apk"
    local game_apk="$WORK_DIR/artifacts/paila-bergretter-debug-apk/bergretter-debug.apk"
    test -f "$release_apk"
    test -f "$tolino_apk"
    test -f "$game_apk"
    mkdir -p "$WORK_DIR/assets"
    cp "$release_apk" "$WORK_DIR/assets/paila-bridge.apk"
    cp "$release_apk" "$WORK_DIR/assets/app-debug.apk"
    local checksum_b64url
    checksum_b64url="$(openssl dgst -sha256 -binary "$WORK_DIR/assets/paila-bridge.apk" | base64 | tr -d '\n' | tr '+/' '-_' | tr -d '=')"
    gh release create "$TAG" \
      "$WORK_DIR/assets/paila-bridge.apk" \
      "$WORK_DIR/assets/app-debug.apk" \
      "$tolino_apk" \
      "$game_apk" \
      --verify-tag \
      --latest=false \
      --title "PAILA $TAG" \
      --notes "Promoted from \`$FULL_SHA\` (CI run $RUN_ID).\n\nAndroid Enterprise QR SHA-256 (Base64URL): \`$checksum_b64url\`"
  }

  if ! publish_release; then
    echo "Warning: git promotion succeeded ($TAG -> $COMMIT_SHA), but creating the GitHub release failed." >&2
    echo "Retry with:" >&2
    echo "  gh run download $RUN_ID --dir /tmp/paila-$TAG -n paila-bridge-release-apk -n paila-tolino-reader-debug-apk -n paila-bergretter-debug-apk && cp /tmp/paila-$TAG/paila-bridge-release-apk/app-release.apk /tmp/paila-$TAG/paila-bridge.apk && cp /tmp/paila-$TAG/paila-bridge-release-apk/app-release.apk /tmp/paila-$TAG/app-debug.apk && gh release create \"$TAG\" /tmp/paila-$TAG/paila-bridge.apk /tmp/paila-$TAG/app-debug.apk /tmp/paila-$TAG/paila-tolino-reader-debug-apk/tolino-reader-debug.apk /tmp/paila-$TAG/paila-bergretter-debug-apk/bergretter-debug.apk --verify-tag --latest=false" >&2
    exit 1
  fi
  echo "[release] Published GitHub release $TAG (--latest=false)"
fi

cat <<EOF

Next step — switch production devices off 'main' (in ~/.paila/paila.env):
  # Track promoted stable branch:
  PAILA_UPDATE_CHANNEL=stable
  # Or track versioned v* release tags only:
  PAILA_UPDATE_CHANNEL=release
EOF
