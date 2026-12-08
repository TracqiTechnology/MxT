#!/usr/bin/env bash
# Runs one bug-zoo test against one historical commit.
#
#   tools/bug-zoo/run-zoo.sh <commit> <test class> <result dir>
#
# The test, the replay harness and the real-file fixtures come from the current
# checkout and are overlaid onto a worktree of <commit>; the app code is the
# commit's own. Prints one word to <result dir>/status:
#   red     the test ran and failed      (expected before the fix)
#   green   the test ran and passed      (expected at the fix)
#   broken  the overlay did not compile, or the test never ran
#   skipped every test was skipped
set -uo pipefail

commit="$1"; test_class="$2"
mkdir -p "$3"; out="$(cd "$3" && pwd)"   # absolute: we cd into the worktree below
repo="$(git rev-parse --show-toplevel)"
fixtures="${ZOO_FIXTURES:-$repo}"
sha="$(git -C "$repo" rev-parse "$commit")"
work="${RUNNER_TEMP:-/tmp}/zoo-$sha"

rm -rf "$work"
git -C "$repo" worktree add --force --detach "$work" "$sha" >/dev/null

# Overlay: harness + zoo support + the one test. Nothing else from the zoo branch.
test_file="src/test/kotlin/${test_class//.//}.kt"
for f in src/test/kotlin/replay/ReplayHarness.kt src/test/kotlin/zoo/ZooSupport.kt "$test_file"; do
  mkdir -p "$work/$(dirname "$f")"
  cp "$repo/$f" "$work/$f"
done
# Fixtures: the files as the user had them (XDF/BIN unchanged since Mar 14; logs added over time).
for d in example/med17 example/med9; do
  mkdir -p "$work/$d"
  cp -R "$fixtures/$d/." "$work/$d/"
done

cd "$work"
export MXT_REPLAY_STRICT=true
gradle_args=()
xml="build/test-results/test/TEST-$test_class.xml"
# Fast path: compile and execute the single zoo test in one Gradle invocation
# (avoids paying two cold JVM/Gradle startups per historical commit). If the
# old tree's own tests fail to compile, no XML report is produced and we fall
# back to stripping unrelated tests / injecting JUnit.
./gradlew --no-daemon test --tests "$test_class" > "$out/test.log" 2>&1 || true
if [[ ! -f "$xml" ]]; then
  cp "$out/test.log" "$out/compile.log"
  # Some historical trees carry their own test files that never compiled on their
  # own. Keep only test support code and the overlay, and try once more.
  echo "Old tree's tests did not compile; retrying with only test support + overlay" | tee -a "$out/compile.log"
  find src/test/kotlin -name '*.kt' \
    ! -path 'src/test/kotlin/support/*' ! -path 'src/test/kotlin/replay/*' \
    ! -path 'src/test/kotlin/zoo/ZooSupport.kt' ! -path "$test_file" -delete
  ./gradlew --no-daemon test --tests "$test_class" > "$out/test.log" 2>&1 || true
  if [[ ! -f "$xml" ]]; then
    # Older still: the build had no JUnit on the test classpath at all.
    echo "Still no compile; retrying with JUnit added by an init script" | tee -a "$out/compile.log"
    gradle_args+=(--init-script "$repo/tools/bug-zoo/test-deps.init.gradle")
    ./gradlew --no-daemon "${gradle_args[@]}" test --tests "$test_class" > "$out/test.log" 2>&1 || true
  fi
  if [[ ! -f "$xml" ]]; then
    cat "$out/test.log" >> "$out/compile.log"
    echo broken > "$out/status"
    echo "overlay did not compile at $commit" > "$out/reason"
    tail -40 "$out/compile.log"
    exit 0
  fi
fi
cp "$xml" "$out/"
read -r tests failures errors skipped < <(python3 - "$xml" <<'PY'
import sys, xml.etree.ElementTree as ET
r = ET.parse(sys.argv[1]).getroot()
print(r.get("tests"), r.get("failures"), r.get("errors"), r.get("skipped"))
PY
)
if (( failures + errors > 0 )); then status=red
elif (( tests > 0 && skipped == tests )); then status=skipped
elif (( tests > 0 )); then status=green
else status=broken; fi
echo "$status" > "$out/status"
# First failure message, for the summary.
python3 - "$xml" > "$out/reason" <<'PY'
import sys, xml.etree.ElementTree as ET
r = ET.parse(sys.argv[1]).getroot()
for tc in r.iter("testcase"):
    for tag in ("failure", "error"):
        e = tc.find(tag)
        if e is not None:
            print((e.get("message") or "").splitlines()[0][:300] if e.get("message") else tag)
            raise SystemExit
PY
echo "$commit $test_class: $status ($tests tests, $failures failures, $errors errors, $skipped skipped)"
