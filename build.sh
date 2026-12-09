#!/bin/bash
# Baut das Plugin und legt unter dist/ eine eigene Jameica-Server-Umgebung an.
# Die GUI-Installation und ~/.jameica/plugins bleiben unverändert.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

JAMEICA_HOME="${JAMEICA_HOME:-$HOME/jameica}"
JAMEICA_WORKDIR="${JAMEICA_WORKDIR:-$HOME/.jameica}"
HIBISCUS="${HIBISCUS_HOME:-}"
if [ -z "$HIBISCUS" ]; then
  for d in "$JAMEICA_WORKDIR/plugins/hibiscus" "$JAMEICA_HOME/plugins/hibiscus"; do
    [ -f "$d/hibiscus.jar" ] && HIBISCUS="$d" && break
  done
fi
[ -f "$JAMEICA_HOME/jameica.jar" ] || { echo "Jameica nicht gefunden unter $JAMEICA_HOME (JAMEICA_HOME setzen)" >&2; exit 1; }
[ -n "$HIBISCUS" ] || { echo "Hibiscus-Plugin nicht gefunden (HIBISCUS_HOME setzen)" >&2; exit 1; }

CP="$JAMEICA_HOME/jameica.jar"
while IFS= read -r jar; do CP="$CP:$jar"; done < <(find -L "$JAMEICA_HOME/lib" "$HIBISCUS" -name '*.jar' | sort)

rm -rf build dist
mkdir -p build dist/plugins/hibiscus.mcp
javac --release 17 -encoding UTF-8 -Xlint:-options -nowarn -cp "$CP" -d build $(find src -name '*.java')
jar cf dist/plugins/hibiscus.mcp/hibiscus.mcp.jar -C build .
cp plugin.xml dist/plugins/hibiscus.mcp/

# Jameica sucht System-Plugins relativ zum Arbeitsverzeichnis: dist/ ist eine
# Hülle um die vorhandene Installation mit genau einem zusätzlichen Plugin.
for f in "$JAMEICA_HOME"/*; do
  name="$(basename "$f")"
  [ "$name" = plugins ] || ln -s "$f" "dist/$name"
done
echo "$JAMEICA_HOME" > dist/.jameica-home
echo "Gebaut: dist/plugins/hibiscus.mcp/hibiscus.mcp.jar"
