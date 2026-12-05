#!/usr/bin/env bash
set -euo pipefail

if (( $# != 2 )); then
  printf 'Usage: bash %s /path/to/pycharm /path/to/ml-llm\n' "$0" >&2
  exit 2
fi

ide="$(cd -- "$1" && pwd -P)"
assistant="$(cd -- "$2" && pwd -P)"
plugin="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
javac="${CODEX_FULL_DIFF_JAVAC:-$ide/jbr/bin/javac}"
if [[ ! -x $javac || ! -f $assistant/lib/ml-llm.jar ]]; then
  printf 'The build needs javac 21 and the installed JetBrains AI Assistant plugin.\n' >&2
  exit 1
fi

build_dir="$plugin/build"
mkdir -p -- "$build_dir"
stage="$(mktemp -d "$build_dir/.build.XXXXXXXX")"
trap 'rm -rf -- "$stage"' EXIT

classes="$stage/classes"
distribution="$stage/distribution"
plugin_name=codex-full-diff-jetbrains
mkdir -p -- "$classes/META-INF" "$classes/codex-runtime" "$distribution/$plugin_name/lib"
classpath="$ide/lib/*:$ide/lib/modules/*:$assistant/lib/*:$assistant/lib/modules/*"
sources="$plugin/src/main/java/io/github/prapeller/codexfulldiff"

"$javac" --release 21 -encoding UTF-8 -proc:none -classpath "$classpath" -d "$classes" "$sources"/*.java
cp -- "$plugin/src/main/resources/META-INF/plugin.xml" "$classes/META-INF/plugin.xml"
cp -- "$plugin/../LICENSE" "$classes/META-INF/LICENSE"
cp -- "$plugin/../codex-full-diff.mjs" "$plugin/../package.json" "$plugin/../npm-shrinkwrap.json" "$classes/codex-runtime/"

(cd -- "$classes" && zip -qr "$distribution/$plugin_name/lib/$plugin_name.jar" .)
(cd -- "$distribution" && zip -qr "$stage/$plugin_name.zip" "$plugin_name")
mv -- "$stage/$plugin_name.zip" "$build_dir/$plugin_name.zip"
printf '%s\n' "$build_dir/$plugin_name.zip"
