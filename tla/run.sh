#!/bin/bash
# run.sh <module> <seconds> [args]
cd "$(dirname "$0")"; m=$1; t=$2; shift 2
timeout $t java -XX:+UseParallelGC -Xmx4g -cp tla2tools.jar tlc2.TLC -nowarning -workers 6 -noGenerateSpecTE -metadir "${TLC_META:-/tmp/tlc-meta}/m_$m" "$@" -config $m.cfg $m.tla > $m.log 2>&1
echo "$m exit=$?"; /usr/bin/grep -E 'violated|Error|No error|distinct states|depth' $m.log | tail -3
