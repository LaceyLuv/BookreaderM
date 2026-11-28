#!/usr/bin/env bash
set -euo pipefail
mobile_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$mobile_root"
evidence_dir="${BOOKREADER_EVIDENCE_DIR:-build/ci-evidence}"
mkdir -p "$evidence_dir"
run_logged() {
  local label="$1"
  shift
  printf 'COMMAND'
  printf ' %q' "$@"
  printf '\n'
  if "$@" 2>&1 | tee "$evidence_dir/$label.log"; then
    printf 'PASS %s exit=0\n' "$label" | tee -a "$evidence_dir/results.txt"
  else
    local pipeline_exit=("${PIPESTATUS[@]}")
    local command_exit="${pipeline_exit[0]}" log_exit="${pipeline_exit[1]}"
    local result=FAIL effective_exit="$command_exit"
    if (( command_exit == 78 )); then result=BLOCKED_ENV; fi
    if (( effective_exit == 0 )); then effective_exit="$log_exit"; fi
    printf '%s %s command_exit=%s log_exit=%s\n' \
      "$result" "$label" "$command_exit" "$log_exit" | tee -a "$evidence_dir/results.txt"
    return "$effective_exit"
  fi
}
: > "$evidence_dir/results.txt"
run_logged doctor ./scripts/doctor.sh
run_logged gradle-version ./gradlew --version
run_logged projects ./gradlew --no-daemon --console=plain projects
run_logged android-tasks ./gradlew --no-daemon --console=plain :androidApp:tasks --all
run_logged shared-tasks ./gradlew --no-daemon --console=plain :shared:tasks --all
run_logged epub-tasks ./gradlew --no-daemon --console=plain :epubAndroid:tasks --all

# Discover from the selected plugins on each run. Missing tasks are a failure,
# never silently replaced with a no-op or skipped.
require_task() {
  local module="$1" task="$2" listing="$3"
  if awk '{print $1}' "$listing" | grep -Fx "$task" >/dev/null; then
    printf 'PASS discovered %s:%s\n' "$module" "$task"
  else
    printf 'FAIL required task %s:%s not present\n' "$module" "$task" >&2
    exit 65
  fi
}
for task in assembleDebug assembleRelease lintDebug testDebugUnitTest assembleDebugAndroidTest; do
  require_task androidApp "$task" "$evidence_dir/android-tasks.log"
done
require_task shared jvmTest "$evidence_dir/shared-tasks.log"
require_task epubAndroid testDebugUnitTest "$evidence_dir/epub-tasks.log"
require_task epubAndroid lintDebug "$evidence_dir/epub-tasks.log"
run_logged clear-old-test-results python3 - <<'PY'
from pathlib import Path

# Only generated XML is removed. Missing declared test outputs make Gradle
# execute tests again; stale reports must not satisfy mandatory-case checks.
removed = 0
for folder in ('androidApp/build/test-results/testDebugUnitTest', 'shared/build/test-results/jvmTest', 'epubAndroid/build/test-results/testDebugUnitTest'):
    for report in Path(folder).glob('TEST-*.xml'):
        report.unlink()
        removed += 1
print(f'Removed {removed} old generated unit/shared XML reports')
PY
run_logged build-and-tests ./gradlew --no-daemon --console=plain --stacktrace \
  :androidApp:assembleDebug :androidApp:assembleRelease :androidApp:lintDebug \
  :androidApp:testDebugUnitTest :androidApp:assembleDebugAndroidTest :shared:jvmTest \
  :epubAndroid:testDebugUnitTest :epubAndroid:lintDebug
run_logged android-unit-results python3 scripts/check-test-results.py \
  android-unit androidApp/build/test-results/testDebugUnitTest
run_logged shared-test-results python3 scripts/check-test-results.py \
  shared-jvm shared/build/test-results/jvmTest

run_logged epub-test-results python3 scripts/check-test-results.py \
  epub-unit epubAndroid/build/test-results/testDebugUnitTest

run_logged release-r8-and-profile-audit python3 - <<'PY'
import json, os, pathlib, subprocess, zipfile

apk = pathlib.Path('androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk')
if not apk.is_file():
    apk = pathlib.Path('androidApp/build/outputs/apk/release/androidApp-release.apk')
assert apk.is_file(), f'FAIL release APK missing: {apk}'
mapping = pathlib.Path('androidApp/build/outputs/mapping/release/mapping.txt')
assert mapping.is_file() and mapping.stat().st_size > 0, 'FAIL R8 mapping.txt missing'

sha = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
evidence_dir = pathlib.Path(os.environ.get('BOOKREADER_EVIDENCE_DIR', 'build/ci-evidence'))
audit_out = evidence_dir / 'release-apk-audit.json'
subprocess.run([
    'python3', 'scripts/audit-apk.py', str(apk),
    '--unsigned', '--source-sha', sha, '--output', str(audit_out),
], check=True)
audit = json.loads(audit_out.read_text(encoding='utf-8'))
assert audit['status'] == 'PASS', audit

with zipfile.ZipFile(apk) as zf:
    names = set(zf.namelist())
    assert 'assets/dexopt/baseline.prof' in names, 'FAIL baseline.prof missing from release APK'
    prof_bytes = len(zf.read('assets/dexopt/baseline.prof'))
    assert prof_bytes > 0, 'FAIL baseline.prof is empty'
    dex_names = sorted(n for n in names if n.startswith('classes') and n.endswith('.dex'))
    assert dex_names, 'FAIL no classes*.dex in release APK'
    all_dex = b''.join(zf.read(n) for n in dex_names)

required_symbols = [
    b'Lorg/readium/r2/navigator/R2BasicWebView;',
    b'onDragStart',
    b'getViewportWidth',
    b'Lorg/bookreader/mobile/epub/EpubHostFragment;',
    b'Lorg/bookreader/mobile/database/BookReaderDatabase_Impl;',
    b'Lorg/bookreader/mobile/epub/BoundedEpubSearchService;',
    b'Landroidx/profileinstaller/ProfileInstallerInitializer;',
]
missing = [s.decode('utf-8') for s in required_symbols if s not in all_dex]
assert not missing, f'FAIL R8 stripped required runtime symbols: {missing}'
print(json.dumps({
    'status': 'PASS',
    'apk': str(apk),
    'apk_bytes': apk.stat().st_size,
    'dex_count': len(dex_names),
    'baseline_prof_bytes': prof_bytes,
    'mapping_bytes': mapping.stat().st_size,
}))
PY

# Schema content must be produced by Room KSP, never hand-created to pass.
run_logged room-schema python3 - <<'PY'
from pathlib import Path
import json
import re

source = Path('shared/src/commonMain/kotlin/org/bookreader/mobile/database/BookReaderDatabase.kt').read_text()
version_match = re.search(r'\bversion\s*=\s*(\d+)\b', source)
if version_match is None:
    raise SystemExit('FAIL explicit current Room database version was not found')
version = int(version_match.group(1))
schema = Path(f'shared/schemas/org.bookreader.mobile.database.BookReaderDatabase/{version}.json')
if not schema.is_file():
    raise SystemExit(f'FAIL current Room schema export is missing: {schema}')
database = json.loads(schema.read_text())['database']
if database['version'] != version or not database['identityHash'] or not database['entities']:
    raise SystemExit(f'FAIL exported Room schema does not describe database version {version}')
print(f'PASS current Room schema version {version}: {schema}')
PY
printf 'NOT_RUN Android instrumentation requires connectedDebugAndroidTest on a device.\n'
