#!/usr/bin/env bash
set -euo pipefail
umask 077
version=$1
incoming=$(dirname "$0")
[[ $version =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ && $incoming =~ ^\.incoming-[0-9]+-[0-9]+$ ]]
mkdir -p releases
target=releases/$version
if [[ -e $target ]]; then
  for file in deploy.py recovery.py release.env compose.yaml compose.transcription.yaml install.sh; do
    cmp "$incoming/$file" "$target/$file"
  done
  rm -- "$incoming"/{deploy.py,recovery.py,release.env,compose.yaml,compose.transcription.yaml,install.sh}
  rmdir "$incoming"
else
  mv -T "$incoming" "$target"
fi
export DOCKER_CONFIG
DOCKER_CONFIG=$(mktemp -d)
trap 'rm -f "$DOCKER_CONFIG/config.json"; rmdir "$DOCKER_CONFIG"' EXIT
docker login ghcr.io --username "$2" --password-stdin
python3 -B "$target/deploy.py" deploy "$version"
