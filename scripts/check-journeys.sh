#!/usr/bin/env bash
# Journey scripts (CORE1): start a demo instance from clean, drive each journey through the public API with no
# person, and remove the instance. Uses its own Compose project, state directory and free port.
set -euo pipefail
task_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$task_root"
mkdir -p target
task_workspace="$(mktemp -d "$task_root/target/journeys.XXXXXX")"
export SANCTITY_DEMO_PROJECT="sanctity-journeys-$$"
export SANCTITY_DEMO_HOME="$task_workspace/instance"
SANCTITY_DEMO_PORT="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
export SANCTITY_DEMO_PORT
task_demo=(python3 scripts/demo-instance.py)
cleanup() {
  "${task_demo[@]}" compose logs --no-color --no-log-prefix sanctity > "$task_workspace/service.log" 2>&1 || true
  "${task_demo[@]}" down --volumes >/dev/null 2>&1 || true
  # Generated passwords and credentials never outlive the check, whatever happened above.
  rm -rf "$SANCTITY_DEMO_HOME"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
printf 'Journey evidence: %s\n' "$task_workspace"

# `up` prints the demo credentials. They are not shown here.
"${task_demo[@]}" down --volumes >/dev/null 2>&1 || true
"${task_demo[@]}" up > "$task_workspace/up.txt"
python3 -c 'import re, sys; print(re.sub(r"sct_[A-Za-z0-9_-]+", "sct_[redacted]", open(sys.argv[1]).read()).split("DEMO CREDENTIALS")[0], end="")' "$task_workspace/up.txt"
rm -f "$task_workspace/up.txt"

task_status=0
python3 scripts/journeys.py "$SANCTITY_DEMO_HOME/instance.json" "$task_root" "$task_workspace" || task_status=$?

if grep -rEq 'sct_|scs_' --exclude-dir=instance "$task_workspace"; then
  echo "A credential reached the retained evidence." >&2
  exit 1
fi
if [[ "$task_status" -ne 0 ]]; then
  echo "Journey check failed. Evidence: $task_workspace" >&2
  exit "$task_status"
fi
printf 'Journey check passed. Evidence: %s\n' "$task_workspace"
