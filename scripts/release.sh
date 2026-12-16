#!/usr/bin/env bash
# 1-command PAILA release & stable promotion helper.
# Usage:
#   ./scripts/release.sh                 # Auto-tag v0.1.<commit-count>, promote origin/stable, push both
#   ./scripts/release.sh v0.2.0          # Use explicit semver tag
#   ./scripts/release.sh --dry-run       # Preview without tagging or pushing
#   ./scripts/release.sh --skip-tests    # Skip local node --test run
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

if [ "$SKIP_TESTS" -eq 0 ]; then
  echo "[release] Running Node test suite..."
  npm test
fi

echo "[release] Preparing release $TAG at main ($COMMIT_SHA)"

if [ "$DRY_RUN" -eq 1 ]; then
  echo "[release] DRY-RUN — would execute:"
  echo "  git tag -a \"$TAG\" -m \"PAILA release $TAG ($COMMIT_SHA)\""
  echo "  git push origin main:stable"
  echo "  git push origin \"$TAG\""
else
  git tag -a "$TAG" -m "PAILA release $TAG ($COMMIT_SHA)"
  git push origin main:stable
  git push origin "$TAG"
  echo "[release] Published $TAG and promoted origin/stable -> $COMMIT_SHA"
fi

cat <<EOF

Next step — switch production devices off 'main' (in ~/.paila/paila.env):
  # Track promoted stable branch:
  PAILA_UPDATE_CHANNEL=stable
  # Or track versioned v* release tags only:
  PAILA_UPDATE_CHANNEL=release
EOF
