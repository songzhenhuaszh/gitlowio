#!/usr/bin/env bash
set -euo pipefail

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
IDEA_CONTENTS="${IDEA_CONTENTS:-/Applications/IntelliJ IDEA.app/Contents}"
JAVAC_BIN="${JAVAC_BIN:-$IDEA_CONTENTS/jbr/Contents/Home/bin/javac}"

if [[ ! -x "$JAVAC_BIN" ]]; then
  echo "[ERROR] 未找到 javac: $JAVAC_BIN" >&2
  exit 1
fi

VERSION="$(python3 -c 'import sys,xml.etree.ElementTree as ET; print(ET.parse(sys.argv[1]).findtext("version"))' "$BASE_DIR/src/main/resources/META-INF/plugin.xml")"
CLASSES_DIR="$BASE_DIR/build/classes"
JAR_PATH="$BASE_DIR/build/lowio-git-guard-${VERSION}.jar"
ZIP_PATH="$BASE_DIR/dist/lowio-git-guard-${VERSION}.zip"

rm -rf "$CLASSES_DIR" "$JAR_PATH" "$ZIP_PATH"
mkdir -p "$CLASSES_DIR" "$BASE_DIR/dist"

CP="$IDEA_CONTENTS/lib/*:$IDEA_CONTENTS/modules/*"

find "$BASE_DIR/src/main/java" -name "*.java" > "$BASE_DIR/build/sources.txt"

"$JAVAC_BIN" \
  --release 17 \
  -encoding UTF-8 \
  -Xlint:unchecked \
  -cp "$CP" \
  -d "$CLASSES_DIR" \
  @"$BASE_DIR/build/sources.txt"

cp -R "$BASE_DIR/src/main/resources/"* "$CLASSES_DIR/"

python3 - "$CLASSES_DIR" "$JAR_PATH" "$ZIP_PATH" << 'PYEOF'
import sys, zipfile
from pathlib import Path

classes_dir = Path(sys.argv[1])
jar_path = Path(sys.argv[2])
zip_path = Path(sys.argv[3])

with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_DEFLATED) as jf:
    jf.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nCreated-By: lowio-git-guard build.sh\r\n\r\n")
    for p in sorted(classes_dir.rglob("*")):
        if p.is_file():
            jf.write(p, p.relative_to(classes_dir).as_posix())

with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(jar_path, f"lowio-git-guard/lib/{jar_path.name}")

print(f"[OK] Built JAR: {jar_path} ({jar_path.stat().st_size} bytes)")
print(f"[OK] Built ZIP: {zip_path} ({zip_path.stat().st_size} bytes)")
PYEOF
