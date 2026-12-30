#!/usr/bin/env bash
# Build, sign, optionally notarize and package the macOS app as a DMG.
set -euo pipefail
cd "$(dirname "$0")/.."

identity="${EASY_TRANSMIT_SIGN_IDENTITY:-}"
profile="${EASY_TRANSMIT_NOTARY_PROFILE:-}"
if [[ -n $profile && -z $identity ]]; then
    echo "公证前需要用 EASY_TRANSMIT_SIGN_IDENTITY 指定 Developer ID 证书。" >&2
    exit 1
fi
if [[ -n ${EASY_TRANSMIT_REQUIRE_SIGNING:-} && ( -z $identity || -z $profile ) ]]; then
    echo "正式发布需要 EASY_TRANSMIT_SIGN_IDENTITY 和 EASY_TRANSMIT_NOTARY_PROFILE。" >&2
    exit 1
fi

./apps/macos/build.sh
app=target/release/Easy-Transmit.app
version=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$app/Contents/Info.plist")
dist="$PWD/target/dist"
mkdir -p "$dist"
suffix=""
if [[ -z $profile ]]; then suffix="-unnotarized"; fi
name="Easy-Transmit-$version-macos-$(uname -m)$suffix.dmg"

notarize() {
    local result status
    local credentials=(--keychain-profile "$profile")
    if [[ -n ${EASY_TRANSMIT_NOTARY_KEYCHAIN:-} ]]; then
        credentials+=(--keychain "$EASY_TRANSMIT_NOTARY_KEYCHAIN")
    fi
    result=$(xcrun notarytool submit "$1" "${credentials[@]}" --wait --output-format json) || true
    echo "$result"
    status=$(plutil -extract status raw -o - - <<<"$result" 2>/dev/null || true)
    if [[ $status != Accepted ]]; then
        echo "公证未通过：$1" >&2
        exit 1
    fi
}

stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
if [[ -n $profile ]]; then
    # Staple the app itself so it opens offline after being copied out.
    ditto -c -k --keepParent "$app" "$stage/app.zip"
    notarize "$stage/app.zip"
    xcrun stapler staple "$app"
    rm "$stage/app.zip"
fi

ditto "$app" "$stage/Easy-Transmit.app"
ln -s /Applications "$stage/Applications"
rm -f "$dist/$name"
# hdiutil intermittently reports "Resource busy" on build machines.
for attempt in 1 2 3; do
    if hdiutil create -quiet -ov -volname Easy-Transmit -srcfolder "$stage" -format UDZO "$dist/$name"; then break; fi
    if [[ $attempt == 3 ]]; then exit 1; fi
    sleep 5
done
if [[ -n $identity ]]; then
    codesign --force --timestamp --sign "$identity" "$dist/$name"
fi
if [[ -n $profile ]]; then
    notarize "$dist/$name"
    xcrun stapler staple "$dist/$name"
    spctl --assess --type execute --verbose "$app"
fi
hdiutil verify -quiet "$dist/$name"
(cd "$dist" && shasum -a 256 "$name" > "$name.sha256")
echo "已生成 target/dist/${name}（$(du -h "$dist/$name" | cut -f1)）"
