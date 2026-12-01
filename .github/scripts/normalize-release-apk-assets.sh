#!/usr/bin/env bash
set -euo pipefail

: "${GH_TOKEN:?GH_TOKEN is required to normalize existing GitHub release assets}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY must be owner/repository}"

# Rename legacy APK assets in-place through GitHub's release-asset API.
# APK bytes and SHA-256 digest values are not modified.
declare -A RENAMES=(
  ["AI-CN-debug.apk"]="Oreshnik-debug.apk"
  ["AI-CN-release.apk"]="Oreshnik-release.apk"
  ["AI-CN-release-unsigned.apk"]="Oreshnik-release-unsigned.apk"
  ["app-debug.apk"]="Oreshnik-debug.apk"
  ["app-release.apk"]="Oreshnik-release.apk"
  ["app-release-unsigned.apk"]="Oreshnik-release-unsigned.apk"
)

TEMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TEMP_ROOT"' EXIT

mapfile -t RELEASE_ROWS < <(
  gh api --paginate "repos/${GITHUB_REPOSITORY}/releases?per_page=100" --jq '.[] | [.id, .tag_name] | @tsv'
)

for release_row in "${RELEASE_ROWS[@]}"; do
  IFS=$'\t' read -r release_id release_tag <<< "$release_row"
  [[ -n "${release_id:-}" && -n "${release_tag:-}" ]] || continue

  while IFS=$'\t' read -r asset_id old_name; do
    [[ -n "${asset_id:-}" && -n "${old_name:-}" ]] || continue
    new_name="${RENAMES["$old_name"]:-}"
    [[ -n "$new_name" ]] || continue

    target_exists="$(gh api "repos/${GITHUB_REPOSITORY}/releases/$release_id/assets?per_page=100" \
      | jq -r --arg target "$new_name" 'any(.[]; .name == $target)')"
    if [[ "$target_exists" == "true" ]]; then
      echo "::error::Release $release_tag contains both a legacy $old_name asset and its target $new_name. Resolve the duplicate before publishing."
      exit 1
    fi

    gh api --method PATCH "repos/${GITHUB_REPOSITORY}/releases/assets/$asset_id" \
      -f "name=$new_name" >/dev/null
    echo "Renamed release $release_tag asset $old_name -> $new_name"
  done < <(
    gh api --paginate "repos/${GITHUB_REPOSITORY}/releases/$release_id/assets?per_page=100" \
      --jq '.[] | [.id, .name] | @tsv'
  )

  assets_json="$(gh api "repos/${GITHUB_REPOSITORY}/releases/$release_id/assets?per_page=100")"
  remaining_legacy="$(jq -r '.[] | select(.name | test("^(AI-CN|app)-(debug|release(-unsigned)?)[.]apk$")) | .name' <<< "$assets_json")"
  if [[ -n "$remaining_legacy" ]]; then
    echo "::error::Legacy APK asset names remain in release $release_tag: $remaining_legacy"
    exit 1
  fi

  # SHA256SUMS stores filenames as well as digest values. Keep the manifest
  # aligned with the renamed assets so sha256sum -c works on every old release.
  has_checksums="$(jq -r 'any(.[]; .name == "SHA256SUMS")' <<< "$assets_json")"
  if [[ "$has_checksums" == "true" ]]; then
    release_tmp="$TEMP_ROOT/$release_id"
    mkdir -p "$release_tmp"
    if ! gh release download "$release_tag" --pattern SHA256SUMS --dir "$release_tmp" \
        --repo "$GITHUB_REPOSITORY" >/dev/null; then
      echo "::error::Could not download SHA256SUMS for release $release_tag"
      exit 1
    fi
    checksum_file="$release_tmp/SHA256SUMS"
    if [[ ! -s "$checksum_file" ]]; then
      echo "::error::SHA256SUMS is missing or empty for release $release_tag"
      exit 1
    fi

    if grep -Eq 'AI-CN-(debug|release(-unsigned)?)[.]apk|app-(debug|release(-unsigned)?)[.]apk' "$checksum_file"; then
      sed -i \
        -e 's/AI-CN-debug[.]apk/Oreshnik-debug.apk/g' \
        -e 's/AI-CN-release[.]apk/Oreshnik-release.apk/g' \
        -e 's/AI-CN-release-unsigned[.]apk/Oreshnik-release-unsigned.apk/g' \
        -e 's/app-debug[.]apk/Oreshnik-debug.apk/g' \
        -e 's/app-release[.]apk/Oreshnik-release.apk/g' \
        -e 's/app-release-unsigned[.]apk/Oreshnik-release-unsigned.apk/g' \
        "$checksum_file"
      if grep -Eq 'AI-CN-(debug|release(-unsigned)?)[.]apk|app-(debug|release(-unsigned)?)[.]apk' "$checksum_file"; then
        echo "::error::Legacy APK filenames remain in SHA256SUMS for $release_tag"
        exit 1
      fi
      gh release upload "$release_tag" "$checksum_file" --repo "$GITHUB_REPOSITORY" --clobber
      echo "Updated SHA256SUMS filenames for release $release_tag"
    fi
  fi
done
