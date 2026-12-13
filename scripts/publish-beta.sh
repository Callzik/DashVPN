#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
[[ "$GITHUB_REF" == refs/heads/beta && "$GITHUB_REPOSITORY" == Callzik/DashVPN ]]
a=$(sed -n 's/.*--version-name \([^ ]*\).*/\1/p' build.sh)
c=$(sed -n 's/.*--version-code \([0-9]*\).*/\1/p' build.sh)
w=$(sed -n 's/^const Version = "\(.*\)"/\1/p' windows/app.go)
pattern='^[0-9]+\.[0-9]+\.[0-9]+-beta\.[0-9]+$'
[[ "$a" =~ $pattern && "$w" =~ $pattern && "$c" =~ ^[0-9]+$ ]]
apk="Velnori-$a.apk"
zip="Velnori-Windows-$w.zip"
mv "dist/Dash-$a.apk" "dist/$apk"
if [[ -f "dist/Dash-Windows-$w.zip" ]]; then
  mv "dist/Dash-Windows-$w.zip" "dist/$zip"
fi
tag="beta-$a"
base="https://github.com/$GITHUB_REPOSITORY/releases/download/$tag"
test -s "dist/$apk"
files=("dist/$apk")
title="Velnori VPN Beta · Android $a"
test -s keystore/update-sign.key.enc
test -n "$DASH_KS_PASS"
# The signing helper expects version.json. Restore the checkout before staging the beta files.
git diff --exit-code HEAD -- version.json version.json.sig
# An Android-only update keeps the existing Windows download and hash.
if [[ -f beta.json && "$(jq -r '.windows.version' beta.json)" == "$w" ]]; then
  windows=$(jq -ce '.windows' beta.json)
else
  test -s "dist/$zip"
  files+=("dist/$zip")
  title+=" · Windows $w"
  windows=$(jq -cn --arg w "$w" --arg url "$base/$zip" --arg hash "$(sha256sum "dist/$zip" | cut -d' ' -f1)" \
    '{version:$w,url:$url,sha256:$hash}')
fi
jq -n --arg a "$a" --argjson c "$c" --arg au "$base/$apk" --argjson windows "$windows" \
  --arg ah "$(sha256sum "dist/$apk" | cut -d' ' -f1)" \
  '{channel:"beta",android:{version:$a,code:$c,url:$au,sha256:$ah},windows:$windows}' > version.json
scripts/sign-version.sh .
mv version.json beta.json
mv version.json.sig beta.json.sig
git restore version.json version.json.sig
git add beta.json beta.json.sig
git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' commit -m "Update beta manifest for $a and $w"
gh release create "$tag" "${files[@]}" --target "$GITHUB_SHA" --prerelease --latest=false \
  --title "$title" --notes-file docs/beta.md
git push origin HEAD:refs/heads/beta
