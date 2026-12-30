#!/usr/bin/env bash
set -euo pipefail
bump=${1:-patch}
description=${2:?Usage: release-preflight.sh patch|minor|major description [vX.Y.Z]}
version=${3:-}
[[ "$bump" =~ ^(major|minor|patch)$ && "$description" =~ [^[:space:]] ]]
cd "$(git rev-parse --show-toplevel)"
[[ $(git branch --show-current) == main && -z $(git status --porcelain) ]] || {
  echo "Expected clean main" >&2; exit 1;
}
git fetch --tags origin main:refs/remotes/origin/main
[[ $(git rev-parse HEAD) == "$(git rev-parse origin/main)" ]] || { echo 'Stale main' >&2; exit 1; }
pattern='^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
latest=$(git tag --sort=-v:refname | grep -E "$pattern" | sed -n '1p' || true)
if [[ -z $version ]]; then
  latest=${latest:-v0.0.0}
  IFS=. read -r major minor patch <<< "${latest#v}"
  case "$bump" in
    major) version=v$((major+1)).0.0 ;;
    minor) version=v$major.$((minor+1)).0 ;;
    patch) version=v$major.$minor.$((patch+1)) ;;
  esac
fi
[[ $version =~ $pattern ]] || { echo 'Invalid version' >&2; exit 1; }
if git show-ref --verify --quiet "refs/tags/$version" || [[ -n $(git tag --points-at HEAD | grep -E "$pattern" || true) ]]; then
  echo 'Already tagged. Use the existing release for deployment.' >&2; exit 1
fi
if [[ -n ${GITHUB_OUTPUT:-} ]]; then
  echo "version=$version" >> "$GITHUB_OUTPUT"
else
  if git rev-parse --verify -q "refs/tags/$latest" >/dev/null; then git diff --stat "$latest" HEAD; fi
  printf 'Target %s (%s)\ngh workflow run release.yml --ref main -f version=%q -f description=%q\n' "$(git rev-parse HEAD)" "$version" "$version" "$description"
fi
