#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-demo}" in
  demo) entry=Demo ;;
  test) entry=BillingChecks ;;
  *) echo 'Usage: bash run.sh [demo|test]' >&2; exit 2 ;;
esac
build="$(mktemp -d)"
trap 'rm -rf "$build"' EXIT
find src/main/java src/test/java -name '*.java' | sort > "$build/sources"
if command -v javac >/dev/null 2>&1; then
  javac -encoding UTF-8 --release 17 -Xlint:all -d "$build" @"$build/sources"
else
  java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 -source 17 -target 17 \
    -Xlint:all,-options -d "$build" @"$build/sources"
fi
java -ea -cp "$build${CLASSPATH:+:$CLASSPATH}" "io.github.xhjiang.billing.$entry"
