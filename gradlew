#!/usr/bin/env bash
# Wrapper Gradle maison (voir README.md pour le pourquoi).
# Essaie plusieurs outils, car tous les environnements Android n'ont pas les mêmes disponibles.
set -e

GRADLE_VERSION="8.7"
CACHE_DIR="$HOME/.gradle-standalone"
GRADLE_DIST="$CACHE_DIR/gradle-$GRADLE_VERSION"
GRADLE_BIN="$GRADLE_DIST/bin/gradle"
URL="https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"

download() {
    local dest="$1"
    if command -v curl >/dev/null 2>&1; then
        curl -L -o "$dest" "$URL"
    elif command -v wget >/dev/null 2>&1; then
        wget -O "$dest" "$URL"
    elif command -v python3 >/dev/null 2>&1; then
        python3 -c "import urllib.request; urllib.request.urlretrieve('$URL', '$dest')"
    elif command -v python >/dev/null 2>&1; then
        python -c "import urllib; urllib.urlretrieve('$URL', '$dest')"
    else
        echo "Aucun outil de telechargement trouve (curl, wget, python3, python)." >&2
        echo "Telecharge $URL toi-meme et place le zip dans : $dest" >&2
        exit 1
    fi
}

extract() {
    local zip="$1" dest="$2"
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$zip" -d "$dest"
    elif command -v jar >/dev/null 2>&1; then
        mkdir -p "$dest" && (cd "$dest" && jar xf "$zip")
    elif command -v python3 >/dev/null 2>&1; then
        python3 -c "import zipfile; zipfile.ZipFile('$zip').extractall('$dest')"
    else
        echo "Aucun outil pour decompresser trouve (unzip, jar, python3)." >&2
        exit 1
    fi
}

if [ ! -x "$GRADLE_BIN" ]; then
    echo "Telechargement de Gradle $GRADLE_VERSION (une seule fois, ~150 Mo)..."
    mkdir -p "$CACHE_DIR"
    ZIP_PATH="$CACHE_DIR/gradle-$GRADLE_VERSION-bin.zip"
    download "$ZIP_PATH"
    extract "$ZIP_PATH" "$CACHE_DIR"
    chmod +x "$GRADLE_BIN"
fi

exec "$GRADLE_BIN" "$@"
