#!/bin/sh
# Host-only QA; use an AArch64 macOS Unicorn library (the Android archive cannot run here).
set -eu
root=$(CDPATH='' cd -- "$(dirname "$0")/../.." && pwd)
: "${PJDV_HOST_QA:?Set to an external scratch directory}"
: "${PJDV_HOST_UNICORN:?Set to the macOS libunicorn.a for version 2.1.4}"
jdk=${JAVA_HOME:-$(/usr/libexec/java_home)}
deps=${PJDV_GUEST_DEPS:-"$root/../PJDV-Android-Tools/guest-unicorn"}
mkdir -p "$PJDV_HOST_QA"
out=$(mktemp -d "$PJDV_HOST_QA/session.XXXXXX")
mkdir "$out/classes"
clang -O2 -c "$deps/include/lz4.c" -o "$out/lz4.o"
compile() {
    clang++ -std=c++17 -O2 -I"$jdk/include" -I"$jdk/include/darwin" -I"$deps/include" "$@" \
        "$out/lz4.o" "$PJDV_HOST_UNICORN"
}
compile "$root/tests/guest-bootstrap/semantics.cpp" -o "$out/semantics"
"$out/semantics"
clang++ -std=c++17 -Wall -Wextra -Werror "$root/tests/guest-bootstrap/transfer-memory.cpp" -o "$out/transfers"
"$out/transfers"
compile "$root/tests/guest-bootstrap/transfer-svc.cpp" -o "$out/transfer-svc"
"$out/transfer-svc"
compile "$root/tests/guest-bootstrap/heap.cpp" -o "$out/heap"
"$out/heap"
compile "$root/tests/guest-bootstrap/threads.cpp" -o "$out/threads"
"$out/threads"
clang++ -std=c++17 -Wall -Wextra -Werror "$root/tests/guest-services/nv-ioctl.cpp" -o "$out/nv-ioctl"
"$out/nv-ioctl"
if [ "$#" -gt 0 ]; then
    compile -dynamiclib "$root/app/src/main/cpp/GuestBootstrap.cpp" -o "$out/libpjdv_bootstrap.dylib"
    "$jdk/bin/javac" -d "$out/classes" "$root/app/src/main/java/org/pjdv/android/GuestBootstrap.java" \
        "$root/app/src/main/java/org/pjdv/android/ProgramIdentity.java" "$root/tests/guest-bootstrap/BootstrapRegression.java"
    for exefs in "$@"; do
        if [ -n "${PJDV_HOST_ROMFS:-}" ]; then
            mkdir -p "$out/private-player"
            "$jdk/bin/java" "-Djava.library.path=$out" -cp "$out/classes" BootstrapRegression "$exefs" mounted \
                3<"$PJDV_HOST_ROMFS" 4<"$out/private-player"
        else
            "$jdk/bin/java" "-Djava.library.path=$out" -cp "$out/classes" BootstrapRegression "$exefs"
        fi
    done
fi
