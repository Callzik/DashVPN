#!/bin/bash
# Publish only the Android beta from beta-android. Keep the existing Windows beta entry.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ "$GITHUB_REF" == refs/heads/beta-android && "$GITHUB_REPOSITORY" == Callzik/DashVPN ]]
version=$(sed -n 's/.*--version-name \([^ ]*\).*/\1/p' build.sh)
code=$(sed -n 's/.*--version-code \([0-9]*\).*/\1/p' build.sh)
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-beta\.[0-9]+$ && "$code" =~ ^[0-9]+$ ]]
tag="beta-$version"
apk="Dash-$version.apk"
url="https://github.com/$GITHUB_REPOSITORY/releases/download/$tag/$apk"
test -s "dist/$apk"
test -s keystore/update-sign.key.enc
test -n "$DASH_KS_PASS"
sha=$(sha256sum "dist/$apk" | cut -d' ' -f1)
git fetch origin refs/heads/beta:refs/remotes/origin/beta refs/heads/main:refs/remotes/origin/main
metadata="$RUNNER_TEMP/metadata"
git worktree add --detach "$metadata" origin/beta
jq -e --argjson c "$code" '.channel == "beta" and .android.code < $c' "$metadata/beta.json"
git show origin/main:version.json | jq -e --argjson c "$code" '.android.code < $c'
# The signing helper reads version.json from the runner checkout only.
git diff --exit-code HEAD -- version.json version.json.sig
jq --arg v "$version" --argjson c "$code" --arg url "$url" --arg hash "$sha" \
  '.android = {version:$v,code:$c,url:$url,sha256:$hash}' "$metadata/beta.json" >version.json
scripts/sign-version.sh .
mv version.json "$metadata/beta.json"
mv version.json.sig "$metadata/beta.json.sig"
git restore version.json version.json.sig
git -C "$metadata" add beta.json beta.json.sig
git -C "$metadata" -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
  commit -m "Update Android beta manifest to $version"
cp docs/android-beta.md "$RUNNER_TEMP/notes.md"
printf '\nSHA-256 `%s`: `%s`\n' "$apk" "$sha" >>"$RUNNER_TEMP/notes.md"
gh release create "$tag" "dist/$apk" --target "$GITHUB_SHA" --prerelease --latest=false \
  --title "Dash VPN · Android $version" --notes-file "$RUNNER_TEMP/notes.md"
git -C "$metadata" push origin HEAD:refs/heads/beta
