#!/usr/bin/env bash
# Create an isolated test-only PostgreSQL cluster. Never reuse an existing DB.
set -euo pipefail
cd "$(dirname "$0")/.."
for executable in initdb pg_ctl createdb python3 mvn; do
  command -v "$executable" >/dev/null || { echo "Missing executable: $executable" >&2; exit 1; }
done
mkdir -p work
task_pg_dir="$(mktemp -d "$PWD/work/pg-tests.XXXXXX")"
task_pg_port="$(python3 - <<'PY'
import socket
with socket.socket() as server:
    server.bind(('127.0.0.1', 0))
    print(server.getsockname()[1])
PY
)"
cleanup() {
  if [ -f "$task_pg_dir/data/postmaster.pid" ]; then
    pg_ctl -D "$task_pg_dir/data" -m fast -w stop >/dev/null
  fi
}
trap cleanup EXIT
initdb -D "$task_pg_dir/data" --auth=trust --username=ff_test > "$task_pg_dir/init.log"
pg_ctl -D "$task_pg_dir/data" -l "$task_pg_dir/server.log" \
  -o "-h 127.0.0.1 -p $task_pg_port -k ''" -w start
createdb -h 127.0.0.1 -p "$task_pg_port" -U ff_test ff_slice2_test
mvn -B -Dfoodfinder.tests.database=local \
  -Dspring.datasource.url="jdbc:postgresql://127.0.0.1:$task_pg_port/ff_slice2_test" \
  -Dspring.datasource.username=ff_test -Dspring.datasource.password= test
