#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/tests
java -m jdk.compiler/com.sun.tools.javac.Main -d build/tests \
    app/src/main/java/org/iriscot/lightmeter/FlickerAnalyzer.java tests/FlickerTest.java
java -cp build/tests org.iriscot.lightmeter.FlickerTest
