#!/bin/bash
set -eu
cd "$(dirname "$0")"
umask 077
splice=${SPLICE_JAR:-$HOME/.local/share/splice/splice.jar}
mkdir -p build
out=$(mktemp -d build/compile.XXXXXXXX)
kotlinc -jvm-target 21 -classpath "$splice" src/desktoppeers/*.kt test/checks/*.kt -d "$out"
jar --create --file "$out/desktoppeers.jar" -C "$out" desktoppeers -C resources .
java -cp "$out/desktoppeers.jar:$splice:$out" checks.Checks "$@"
mv "$out/desktoppeers.jar" build/desktoppeers.jar
