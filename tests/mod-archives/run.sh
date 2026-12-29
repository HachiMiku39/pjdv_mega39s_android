#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ -z "${JAVA_HOME:-}" ]]; then export JAVA_HOME="$(/usr/libexec/java_home -v 21)"; fi
v=third_party/ModRAR
src=app/src/main/java/org/pjdv/android
mkdir -p build
out=$(mktemp -d "$PWD/build/archive-tests.XXXXXX")
echo "$out"
(cd "$v"; shasum -a 256 -c SHA256SUMS >/dev/null)
cmp "$v/COPYING" app/src/main/assets/licenses/libarchive.txt
python3 -B tests/mod-archives/fixtures.py "$out/fixtures"
clang -std=gnu11 -O1 -dynamiclib -fvisibility=hidden -D'PLATFORM_CONFIG_H="darwin_config.h"' \
  -I"$v" -I"$v/include" -I"$v/src" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" \
  app/src/main/cpp/ModRar.c "$v"/src/*.c -liconv -lz -o "$out/libpjdv_rar.dylib"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$out" "$src"/GameMod{Store,Layers,Sprites,Analysis,Archive,Composer,Farc,Formats,PcSongConverter,Usm}.java "$src"/RomFsReader.java "$src"/M39SongProfiles.java \
  tests/eden-core/{ModAnalysisBoundaries,GameModRegression,ModCompositionTest}.java tests/mod-archives/ArchiveTest.java
run_test() {
    local testname="$1"
    shift
    "$JAVA_HOME/bin/java" -ea -Xcheck:jni -Xmx48m -Djava.library.path="$out" -cp "$out" "$testname" "$@"
}
run_test GameModRegression "$out/existing"
run_test org.pjdv.android.ModAnalysisBoundaries "$out"
run_test org.pjdv.android.ModCompositionTest "$out"
run_test org.pjdv.android.ArchiveTest "$out/fixtures" "$out/store"
