#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
[[ "$GITHUB_REF" == refs/heads/beta && "$GITHUB_REPOSITORY" == Callzik/DashVPN ]]
a=$(sed -n 's/.*--version-name \([^ ]*\).*/\1/p' build.sh)
c=$(sed -n 's/.*--version-code \([0-9]*\).*/\1/p' build.sh)
w=$(sed -n 's/^const Version = "\(.*\)"/\1/p' windows/app.go)
pattern='^[0-9]+\.[0-9]+\.[0-9]+-beta\.[0-9]+$'
[[ "$a" =~ $pattern && "$w" =~ $pattern && "$c" =~ ^[0-9]+$ ]]
apk="Dash-$a.apk"
zip="Dash-Windows-$w.zip"
tag="beta-$a"
base="https://github.com/$GITHUB_REPOSITORY/releases/download/$tag"
test -s "dist/$apk"
test -s "dist/$zip"
test -s keystore/update-sign.key.enc
test -n "$DASH_KS_PASS"
# The signing helper expects version.json. Restore the checkout before staging the beta files.
git diff --exit-code HEAD -- version.json version.json.sig
jq -n --arg a "$a" --arg w "$w" --argjson c "$c" --arg au "$base/$apk" --arg wu "$base/$zip" \
  --arg ah "$(sha256sum "dist/$apk" | cut -d' ' -f1)" --arg wh "$(sha256sum "dist/$zip" | cut -d' ' -f1)" \
  '{channel:"beta",android:{version:$a,code:$c,url:$au,sha256:$ah},windows:{version:$w,url:$wu,sha256:$wh}}' > version.json
scripts/sign-version.sh .
mv version.json beta.json
mv version.json.sig beta.json.sig
git restore version.json version.json.sig
git add beta.json beta.json.sig
git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' commit -m "Update beta manifest for $a and $w"
gh release create "$tag" "dist/$apk" "dist/$zip" --target "$GITHUB_SHA" --prerelease --latest=false \
  --title "Dash Beta · Android $a · Windows $w" --notes-file docs/beta.md
git push origin HEAD:refs/heads/beta
