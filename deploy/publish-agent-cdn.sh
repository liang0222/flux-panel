#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

version=${1:?Usage: publish-agent-cdn.sh VERSION AGENT_ASSET_DIRECTORY}
assets=$(cd -- "${2:?Missing Agent asset directory}" && pwd)
[[ $version =~ ^2\.0\.7-beta-r[1-9][0-9]*$ ]] || exit 1
python3 -I deploy/check-release.py "$version" "$assets"

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
for arch in amd64 arm64; do
  gzip -n -9 -c -- "$assets/gost-$arch" > "$work/gost-$arch.gz"
  # jsDelivr serves GitHub files up to 20 MB. Check before publishing the tag.
  [[ $(wc -c < "$work/gost-$arch.gz") -le 20000000 ]] || {
    echo "Compressed Agent $arch exceeds the CDN file size limit." >&2
    exit 1
  }
done
cp -- "$assets/SHA256SUMS" "$work/SHA256SUMS"
git rev-parse HEAD > "$work/SOURCE_COMMIT"
if [[ -f $assets/flux-panel-linux-amd64.tar.gz || -f $assets/flux-panel-linux-arm64.tar.gz ]]; then
  # The release commit predates the Docker build. Bind both archive digests
  # to that commit on the same immutable tag as the Agent binaries.
  (cd "$assets" && sha256sum flux-panel-linux-{amd64,arm64}.tar.gz) > "$work/PANEL_SHA256SUMS"
  printf '# revision %s\n' "$(cat "$work/SOURCE_COMMIT")" >> "$work/PANEL_SHA256SUMS"
fi

# Keep binaries on a separate immutable tag with no source-history parent.
# Reruns must confirm the existing tree, so published assets cannot drift.
tree=$(
  files=(gost-amd64.gz gost-arm64.gz SHA256SUMS SOURCE_COMMIT)
  if [[ -f $work/PANEL_SHA256SUMS ]]; then files+=(PANEL_SHA256SUMS); fi
  for file in "${files[@]}"; do
    blob=$(git hash-object -w -- "$work/$file")
    printf '100644 blob %s\t%s\n' "$blob" "$file"
  done | git mktree
)
tag="agent-$version"
remote="https://github.com/${GITHUB_REPOSITORY:-liang0222/flux-panel}.git"
git_auth=(git -c credential.helper= -c 'credential.helper=!gh auth git-credential')
existing=$("${git_auth[@]}" ls-remote --tags "$remote" "refs/tags/$tag")
if [[ -n $existing ]]; then
  "${git_auth[@]}" fetch --no-tags --depth=1 "$remote" "refs/tags/$tag"
  [[ $(git rev-parse 'FETCH_HEAD^{tree}') == "$tree" ]] || {
    echo "Published CDN tag $tag differs from these release assets." >&2
    exit 1
  }
else
  commit=$(printf 'Agent CDN assets for %s\n' "$version" |
    git -c user.name=github-actions\[bot\] -c user.email=41898282+github-actions\[bot\]@users.noreply.github.com \
      commit-tree "$tree")
  "${git_auth[@]}" push "$remote" "$commit:refs/tags/$tag"
fi
echo "Verified immutable CDN assets for $version."
