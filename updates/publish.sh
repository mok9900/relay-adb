#!/usr/bin/env bash
# GitHub Actions: publish an immutable archive, then advance one atomic Git index object.
set -euo pipefail
umask 077
: "${GITHUB_REPOSITORY:?}" "${GITHUB_SHA:?}" "${RUNNER_TEMP:?}" "${GH_TOKEN:?}"
: "${RELAY_UPDATE_KEY_PEM_B64:?Configure the independent update signing key in repository Secrets}"
channel="$1"; target_tag="$2"
case "$channel" in stable|beta|nightly|emergency) ;; *) exit 2;; esac
[[ "$target_tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
in="updates/channels/$channel.json"
work="$(mktemp -d "$RUNNER_TEMP/relay-publish.XXXX")"
trap 'rm -rf "$work"' EXIT
[[ "$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/main" --jq .object.sha)" == "$GITHUB_SHA" ]]
gh release download "$target_tag" -R "$GITHUB_REPOSITORY" -p build.json -O "$work/build.json"
gh release download "$target_tag" -R "$GITHUB_REPOSITORY" -p Relay-ADB.apk -O "$work/Relay-ADB.apk"
[[ "$(jq -r '.apkSha256' "$work/build.json")" == "$(sha256sum "$work/Relay-ADB.apk" | cut -d ' ' -f1)" ]]
[[ "$(jq -r '.certificateSha256' "$work/build.json")" == "$(cat distribution/apk-signer-sha256.txt)" ]]
jq '{applicationId,buildId,gitSha,apkSha256,certificateSha256,adbEngine,hotfixEngine,configSchema,databaseSchema,migration,defaultsSha256}' "$work/build.json" > "$work/expected.json"
seq="$(python3 updates/validate.py "$in" --channel "$channel" --publish --expected-build "$work/expected.json" --print-sequence)"
version="$(jq -r '.versionCode' "$work/build.json")"
jq -e --argjson v "$version" '.compatibility.minAppCode == $v and .compatibility.maxAppCode == $v' "$in" >/dev/null
if jq -e '.apk != null' "$in" >/dev/null; then
  offer_tag="$(jq -r '.apk.tag' "$in")"
  offer_asset="$(jq -r '.apk.asset' "$in")"
  gh release download "$offer_tag" -R "$GITHUB_REPOSITORY" -p build.json -O "$work/offer-build.json"
  gh release download "$offer_tag" -R "$GITHUB_REPOSITORY" -p "$offer_asset" -O "$work/offer.apk"
  jq -ne --slurpfile manifest "$in" --slurpfile build "$work/offer-build.json" '
    $manifest[0].apk as $o | $build[0] as $b |
    $b.applicationId=="kr.dot.relay" and $o.versionCode==$b.versionCode and $o.versionName==$b.versionName
     and $o.sha256==$b.apkSha256 and $o.certificateSha256==$b.certificateSha256 and $o.bytes==$b.apkBytes
  ' >/dev/null
  [[ "$(jq -r '.apk.sha256' "$in")" == "$(sha256sum "$work/offer.apk" | cut -d ' ' -f1)" ]]
  [[ "$(jq -r '.apk.bytes' "$in")" == "$(stat -c%s "$work/offer.apk")" ]]
fi
# No historical archive may have the same or a higher per-channel sequence.
prefix="hotfix-$channel-"
gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100"   --jq '.[] | select(.draft == false) | .tag_name' > "$work/releases"
while IFS= read -r tag; do
  if [[ "$tag" == "$prefix"* ]]; then
    floor="${tag#"$prefix"}"
    [[ "$floor" =~ ^[1-9][0-9]{0,17}$ ]]
    [[ "$seq" -gt "$floor" ]]
  fi
done < "$work/releases"
build_id="$(jq -er .targetBuild.buildId "$in")"
[[ "$build_id" =~ ^relay-[0-9]+-[0-9a-f]{40}$ ]]
index="feeds/update-$channel/$build_id.json"
# Fail closed until the branch has been bootstrapped. This also distinguishes absence from API error.
head="$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/update-index" --jq .object.sha)"
tree="$(gh api "repos/$GITHUB_REPOSITORY/git/commits/$head" --jq .tree.sha)"
gh api "repos/$GITHUB_REPOSITORY/git/trees/$tree?recursive=1" > "$work/tree.json"
jq -e '.truncated == false' "$work/tree.json" >/dev/null
old="$(jq -r --arg p "$index" '.tree[] | select(.path==$p and .type=="blob") | .sha' "$work/tree.json")"
if [[ -n "$old" ]]; then
  gh api "repos/$GITHUB_REPOSITORY/git/blobs/$old" --jq .content | base64 -d > "$work/old-index"
  jq -er .body "$work/old-index" | base64 -d > "$work/old-body"
  jq -er .signature "$work/old-index" | base64 -d > "$work/old-signature.der"
  [[ "$(jq -er .sha256 "$work/old-index")" == "$(sha256sum "$work/old-body" | cut -d ' ' -f1)" ]]
  openssl pkey -pubin -inform DER -in app/src/main/assets/updates/public-key.der -out "$work/index-pub.pem"
  openssl dgst -sha256 -verify "$work/index-pub.pem" -signature "$work/old-signature.der" "$work/old-body"
  read -r g r < <(python3 updates/validate.py "$in" --channel "$channel" --print-revision)
  read -r og or < <(python3 updates/validate.py "$work/old-body" --channel "$channel" --print-revision)
  (( g > og || (g == og && r > or) ))
fi
printf '%s' "$RELAY_UPDATE_KEY_PEM_B64" | base64 -d > "$work/key.pem"
pin=app/src/main/assets/updates/public-key.der
openssl pkey -in "$work/key.pem" -pubout -outform DER -out "$work/pub.der"
cmp "$pin" "$work/pub.der"
openssl pkey -pubin -inform DER -in "$pin" -out "$work/pub.pem"
cp "$in" "$work/update.json"
openssl dgst -sha256 -sign "$work/key.pem" -out "$work/signature.der" "$work/update.json"
openssl dgst -sha256 -verify "$work/pub.pem" -signature "$work/signature.der" "$work/update.json"
openssl base64 -A -in "$work/signature.der" -out "$work/update.sig"
sha256sum "$work/update.json" | cut -d ' ' -f1 > "$work/update.sha256"
python3 updates/make_envelope.py "$work/update.json" "$work/update.sig" "$work/update.sha256" "$work/index.json"
[[ "$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/main" --jq .object.sha)" == "$GITHUB_SHA" ]]
gh release create "$prefix$seq" "$work/update.json" "$work/update.sig" "$work/update.sha256"   -R "$GITHUB_REPOSITORY" --target "$GITHUB_SHA" --prerelease --title "Relay data update $channel / $seq"   --notes "Immutable signed manifest for $build_id. The public index changes only after assets are downloadable."
mkdir "$work/readback"
gh release download "$prefix$seq" -R "$GITHUB_REPOSITORY" --dir "$work/readback"
for file in update.json update.sig update.sha256; do cmp "$work/$file" "$work/readback/$file"; done
[[ "$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/main" --jq .object.sha)" == "$GITHUB_SHA" ]]
[[ "$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/update-index" --jq .object.sha)" == "$head" ]]
blob="$(base64 -w0 "$work/index.json")"
jq -n --arg blob "$blob" --arg prior "$old" --arg message "Advance signed $channel index to $seq"   '{message:$message,content:$blob,branch:"update-index"} + (if $prior=="" then {} else {sha:$prior} end)' > "$work/put.json"
gh api --method PUT "repos/$GITHUB_REPOSITORY/contents/$index" --input "$work/put.json" --jq .content.sha
gh api "repos/$GITHUB_REPOSITORY/contents/$index?ref=update-index" --jq .content | base64 -d > "$work/index-readback.json"
cmp "$work/index.json" "$work/index-readback.json"
