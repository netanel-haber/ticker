#!/usr/bin/env bash
# Requires a JDK 17+, curl and unzip.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
repo=$PWD
data="$HOME/.local/share/ticker"
lib="$HOME/.cache/ticker/api35"
key="$data/signing"
if [[ -d $data/jdk ]]; then
    export PATH="$data/jdk/bin:$PATH" LD_LIBRARY_PATH="$data/jdk/lib:${LD_LIBRARY_PATH:-}"
fi
command -v javac >/dev/null || { echo 'Install a JDK (17 or newer) first.' >&2; exit 1; }
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"

google=https://dl.google.com/android/repository
mkdir -p "$lib/android-15" "$key" assets res/{xml,layout,drawable}
if [[ ! -s $lib/android.jar ]]; then
    curl -fsSL --retry 2 "$google/platform-35_r02.zip" -o sdk.zip
    unzip -jq sdk.zip '*/android.jar'
    mv android.jar "$lib/"
fi
case $(uname -s) in
    Darwin) os=macosx ;;
    MINGW*|MSYS*|CYGWIN*) os=windows ;;
    *) os=linux ;;
esac
export PATH="$lib/android-15:$PATH"
if [[ -n ${TERMUX_VERSION:-} ]]; then
    export LD_LIBRARY_PATH="$lib:${LD_LIBRARY_PATH:-}"
    if ! command -v aapt >/dev/null; then
        mkdir -p lists/partial
        apt=(apt-get -o Dir::State::lists="$work/lists")
        "${apt[@]}" update
        "${apt[@]}" download aapt libc++ fmt libzopfli
        for pkg in *.deb; do dpkg-deb -x "$pkg" tools; done
        cp tools"$PREFIX"/lib/{libc++_shared,libfmt,libzopfli}.so "$lib/"
        cp tools"$PREFIX"/bin/{aapt,zipalign} "$lib/android-15/"
    fi
fi
if [[ ! -s $lib/d8.jar || ! -s $lib/apksigner.jar ]] || ! command -v aapt >/dev/null; then
    curl -fsSL --retry 2 "$google/build-tools_r35_$os.zip" -o tools.zip
    unzip -joq tools.zip '*/lib/d8.jar' '*/lib/apksigner.jar' -d "$lib"
    if ! command -v aapt >/dev/null; then
        if [[ $os == windows ]]; then
            unzip -oq tools.zip '*/aapt.exe' '*/zipalign.exe' 'android-15/libwinpthread-1.dll' -d "$lib"
        else
            unzip -oq tools.zip '*/aapt' '*/zipalign' '*/lib64/libc++*' -d "$lib"
        fi
    fi
fi

cp "$repo/widget.xml" res/xml/
cp "$repo/card.xml" res/layout/
cp "$repo/icon.xml" res/drawable/
cp "$repo/ticker.html" assets/
aapt package -m -M "$repo/AndroidManifest.xml" -S res -A assets -I "$lib/android.jar" \
    --custom-package ticker -J . -F app.apk
javac --release 17 -encoding UTF-8 -cp "$lib/android.jar" -d . "$repo/MainActivity.java" ticker/R.java
java -Xmx320m -cp "$lib/d8.jar" com.android.tools.r8.D8 --min-api 28 --lib "$lib/android.jar" ticker/*.class
aapt add app.apk classes.dex
zipalign -f 4 app.apk aligned.apk

if [[ ! -f $key/key.p12 ]]; then
    head -c 32 /dev/urandom | base64 > "$key/pass"
    keytool -genkeypair -alias ticker -keyalg RSA -keysize 2048 -validity 10000 -dname CN=Ticker \
        -keystore "$key/key.p12" -storepass:file "$key/pass"
fi
apk=Ticker-1.0.apk
java -jar "$lib/apksigner.jar" sign --ks "$key/key.p12" --ks-pass "file:$key/pass" \
    --v4-signing-enabled false --out "$apk" aligned.apk
java -jar "$lib/apksigner.jar" verify "$apk"
cp "$apk" "$repo/"
echo "$repo/$apk"
