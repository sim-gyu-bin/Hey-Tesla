#!/usr/bin/env bash
set +x
set -euo pipefail
export HEY_TESLA_E2E_PYTHON="${HEY_TESLA_E2E_PYTHON:-python3}"
if [[ "$HEY_TESLA_E2E_PYTHON" == */* && "$HEY_TESLA_E2E_PYTHON" != /* ]]; then
  export HEY_TESLA_E2E_PYTHON="$PWD/$HEY_TESLA_E2E_PYTHON"
fi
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

if ! "$HEY_TESLA_E2E_PYTHON" -B -c 'import numpy, sherpa_onnx; assert sherpa_onnx.__version__ == "1.13.8"' >/dev/null 2>&1; then
  printf '%s\n' 'HEY_TESLA_E2E_PYTHON에 NumPy·sherpa-onnx 1.13.8이 설치된 Python을 지정하세요.' >&2
  exit 2
fi

exec ./gradlew :app:testDebugUnitTest -Dheytesla.realSileroHostTest=true \
  --tests 'com.heytesla.app.e2e.TeslaVoiceLiveE2ETest' \
  --tests 'com.heytesla.app.speech.product.GeminiLiveStreamTest'
