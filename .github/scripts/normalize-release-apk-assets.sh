#!/usr/bin/env bash
set -euo pipefail

: "${GH_TOKEN:?GH_TOKEN is required to normalize existing GitHub release assets}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY must be owner/repository}"

# Rename legacy APK assets in-place through GitHub's release-asset API.
# This only changes asset filenames; release binaries and checksums are untouched.
declare -A RENAMES=(
  ["AI-CN-debug.apk"]="Oreshnik-debug.apk"
  ["AI-CN-release.apk"]="Oreshnik-release.apk"
  ["AI-CN-release-unsigned.apk"]="Oreshnik-release-unsigned.apk"
  ["app-debug.apk"]="Oreshnik-debug.apk"
  ["app-release.apk"]="Oreshnik-release.apk"
  ["app-release-unsigned.apk"]="Oreshnik-release-unsigned.apk"
)

mapfile -t RELEASE_IDS < <(
  gh api --paginate "repos/${GITHUB_REPOSITORY}/releases?per_page=100" --jq '.[].id'
)

for release_id in "${RELEASE_IDS[@]}"; do
  while IFS=$'\t' read -r asset_id old_name; do
    [[ -n "${asset_id:-}" && -n "${old_name:-}" ]] || continue
    new_name="${RENAMES["$old_name"]:-}"
    [[ -n "$new_name" ]] || continue

    target_exists="$(gh api "repos/${GITHUB_REPOSITORY}/releases/$release_id/assets?per_page=100" \
      | jq -r --arg target "$new_name" 'any(.[]; .name == $target)')"
    if [[ "$target_exists" == "true" ]]; then
      echo "::warning::Release $release_id already has $new_name; leaving duplicate legacy asset $old_name untouched."
      continue
    fi

    gh api --method PATCH "repos/${GITHUB_REPOSITORY}/releases/assets/$asset_id" \
      -f "name=$new_name" >/dev/null
    echo "Renamed release $release_id asset $old_name -> $new_name"
  done < <(
    gh api --paginate "repos/${GITHUB_REPOSITORY}/releases/$release_id/assets?per_page=100" \
      --jq '.[] | [.id, .name] | @tsv'
  )
done
