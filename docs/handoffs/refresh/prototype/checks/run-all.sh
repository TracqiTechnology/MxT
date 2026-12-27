#!/bin/sh
# Runs every check of the prototype under Node (18 or newer). Each line a check prints is one sentence of expected behaviour.
cd "$(dirname "$0")" || exit 1
fail=0
for t in *-test.js every-page-renders.js nothing-greyed.js; do echo "== $t"; node "$t" | tail -3 || fail=1; done
for car in s4 ar gti a3 rs3 tt rs3o; do node walk.js "$car" > /dev/null || fail=1; done
exit $fail
