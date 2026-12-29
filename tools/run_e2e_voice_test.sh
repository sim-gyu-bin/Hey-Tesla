#!/usr/bin/env bash
set +x
set -euo pipefail
# 호출자의 경로를 고정한다. Gradle 워커는 app/에서 실행된다.
for name in HEY_TESLA_LIVE_KEY_FILE HEY_TESLA_E2E_EXTRA_WAV_DIR HEY_TESLA_E2E_PYTHON; do
  value="${!name:-}"
  if [[ -z "$value" || "$value" == /* ]]; then continue; fi
  if [[ "$name" != HEY_TESLA_E2E_PYTHON || "$value" == */* ]]; then
    export "$name=$PWD/$value"
  fi
done
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

is_supported_jdk() {
  [[ -n "$1" && -x "$1/bin/java" && -x "$1/bin/javac" ]] &&
    "$1/bin/java" -version 2>&1 | grep -E 'version "(21|25)([.+"-])' >/dev/null
}

mac_java_home() { /usr/libexec/java_home -F -v "$1" 2>/dev/null || true; }
path_java_home=$({ java -XshowSettings:properties -version 2>&1 || true; } |
  awk -F ' = ' '/^[[:space:]]*java.home = / { print $2 }')
for candidate in "${JAVA_HOME:-}" "$path_java_home" \
  '/Applications/Android Studio.app/Contents/jbr/Contents/Home' \
  "$(mac_java_home 25)" "$(mac_java_home 21)"; do
  if is_supported_jdk "$candidate"; then
    export JAVA_HOME="$candidate"
    break
  fi
done
if ! is_supported_jdk "${JAVA_HOME:-}"; then
  printf '%s\n' 'JDK 21 또는 25를 설치하고 JAVA_HOME을 지정하세요.' >&2
  exit 2
fi

# 키는 JVM만 파일에서 읽는다. 셸은 파일의 존재 여부만 본다.
if [[ -z "${HEY_TESLA_LIVE_KEY_FILE:-}" || ! -f "$HEY_TESLA_LIVE_KEY_FILE" || ! -r "$HEY_TESLA_LIVE_KEY_FILE" || ! -s "$HEY_TESLA_LIVE_KEY_FILE" ]]; then
  printf '%s\n' 'HEY_TESLA_LIVE_KEY_FILE에 비어 있지 않고 읽을 수 있는 키 파일을 지정하세요.' >&2
  exit 2
fi
if [[ -z "${HEY_TESLA_E2E_PYTHON:-}" ]]; then
  neighbor="$(dirname -- "$HEY_TESLA_LIVE_KEY_FILE")/.venv/bin/python"
  export HEY_TESLA_E2E_PYTHON=python3
  if [[ -x "$neighbor" ]]; then export HEY_TESLA_E2E_PYTHON="$neighbor"; fi
fi
if ! "$HEY_TESLA_E2E_PYTHON" -B -c 'import numpy, sherpa_onnx; assert sherpa_onnx.__version__ == "1.13.8"' >/dev/null 2>&1; then
  printf '%s\n' 'HEY_TESLA_E2E_PYTHON에 NumPy·sherpa-onnx 1.13.8이 설치된 Python을 지정하세요.' >&2
  exit 2
fi

# Gradle --info 전체 출력 대신 고정 형식의 비민감 상태만 노출한다.
printf '%-25s %-12s %-26s %-16s %7s %6s %6s %s\n' \
  CASE ENGINE GUARD FALLBACK MS ACTION BODY RESULT
set +e
./gradlew :app:testDebugUnitTest --tests 'com.heytesla.app.e2e.TeslaVoiceLiveE2ETest' \
  --rerun-tasks --info --console=plain 2>&1 | awk '
  /^[[:space:]]*VOICE_E2E [A-Z0-9_]+ engine=(NONE|OPENAI_LIVE|ZIPFORMER) guard=[A-Z_]+ fallback=[A-Z_]+ ms=-?[0-9]+ action=[0-9]+ body=(true|false) (PASS|FAIL) stage=[A-Z_]+$/ {
    for (i=3; i<=8; i++) sub(/^[a-z]+=/, "", $i)
    printf "%-25s %-12s %-26s %-16s %7s %6s %6s %s (%s)\n", $2,$3,$4,$5,$6,$7,$8,$9,$10
    if ($2 !~ /^EXTRA_/) seen++
    if ($9 == "FAIL") failures++
    fflush()
  }
  END {
    if (seen != 7) { print "E2E 필수 결과: " (seen+0) "/7"; exit 1 }
    if (failures) exit 1
  }'
result=$?
if (( result != 0 )); then
  printf '%s\n' 'E2E 실패. 위 상태 코드 또는 테스트 보고서의 고정 오류 코드를 확인하세요.' >&2
fi
exit "$result"
