#!/usr/bin/env bash
set -euo pipefail

repo=$1
tag=$2
cd -- "$3"
assets=(CamOverlay-TV.apk CamOverlay-Remote.apk SHA256SUMS revision.txt)
revision=$(cat revision.txt)
if [[ $(gh api "repos/$repo/commits/$tag" --jq .sha) != "$revision" ]]; then
  echo 'The release tag does not point to the signed revision.' >&2
  exit 1
fi

expected=$(sha256sum CamOverlay-TV.apk CamOverlay-Remote.apk)
if [[ $(cat SHA256SUMS) != "$expected" ]]; then
  echo 'The signed APKs failed the checksum check.' >&2
  exit 1
fi

tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
if ! draft=$(gh release view "$tag" -R "$repo" --json isDraft --jq .isDraft); then
  gh release create "$tag" -R "$repo" --verify-tag --draft \
    --title "CamOverlay ${tag#v}" --generate-notes
  draft=true
fi

if [[ $draft == true ]]; then
  gh release upload "$tag" -R "$repo" --clobber "${assets[@]}"
fi
gh release download "$tag" -R "$repo" -D "$tmp" \
  -p CamOverlay-TV.apk -p CamOverlay-Remote.apk -p SHA256SUMS -p revision.txt
cmp revision.txt "$tmp/revision.txt"

if [[ $draft == true ]]; then
  for asset in "${assets[@]}"; do
    cmp -- "$asset" "$tmp/$asset"
  done
  gh release edit "$tag" -R "$repo" --draft=false --latest
else
  existing=$(cd "$tmp" && sha256sum CamOverlay-TV.apk CamOverlay-Remote.apk)
  if [[ $(cat "$tmp/SHA256SUMS") != "$existing" ]]; then
    echo 'The published APKs failed the checksum check.' >&2
    exit 1
  fi
  echo "$tag is already published."
fi
