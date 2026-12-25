#!/bin/sh
# Usage: run.sh TEMPORARY_OUTPUT_DIR [optional local stgpv266.farc]
set -eu
out=${1:?Pass a temporary output directory outside the source tree}
shift
mkdir -p "$out"
out=$(cd "$out" && pwd)
case "${1:-}" in /*|"") ;; *) set -- "$PWD/$1";; esac
cd "$(dirname "$0")/../.."
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -Itools/eden tests/visual-style/args.cpp -o "$out/style-args"
"$out/style-args"
"${CXX:-c++}" -std=c++20 -pthread -Wall -Wextra -Werror -Itools/eden tests/visual-style/session.cpp -o "$out/style-session"
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -Itools/eden tests/visual-style/render.cpp -o "$out/style-render"
"$out/style-render"
"$out/style-session"
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -Itools/eden tests/visual-style/notice.cpp -o "$out/style-notice"
"$out/style-notice"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -d "$out" app/src/main/java/org/pjdv/android/VisualStyleStore.java tests/visual-style/StoreTest.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -ea -cp "$out" org.pjdv.android.StoreTest "$out" "$@"
