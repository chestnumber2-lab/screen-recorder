#!/bin/bash
set -e
cd "$(dirname "$0")/.."
mkdir -p build/unit
S=app/src/main/java/io/github/chestnumber2lab/screenrecorder
javac -d build/unit $S/Timeline.java $S/AudioMixer.java test/unit/ClockTest.java
java -cp build/unit io.github.chestnumber2lab.screenrecorder.ClockTest
