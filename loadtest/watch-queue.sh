#!/usr/bin/env bash
# Samples Prometheus every 5s during a load run: queue depth, verdict throughput,
# accepted submissions, SSE emitters. Usage: watch-queue.sh <outfile.csv>
set -u
OUT=${1:-/tmp/lt-watch.csv}
echo "ts,queue_ready,exec_count,accepted_total,sse_emitters" > "$OUT"
pval() {
  curl -s -m 3 'http://localhost:9090/api/v1/query' --data-urlencode "query=$1" \
    | python3 -c 'import json,sys
r = json.load(sys.stdin)["data"]["result"]
print(r[0]["value"][1] if r else "")' 2>/dev/null
}
while true; do
  TS=$(date +%s)
  Q=$(pval 'rabbitmq_queue_messages_ready{queue="execution-queue"}')
  E=$(pval 'sum(judge_execution_seconds_count)')
  A=$(pval 'sum(judge_submissions_total{outcome="accepted"})')
  S=$(pval 'sum(sse_emitters_active)')
  echo "$TS,$Q,$E,$A,$S" >> "$OUT"
  sleep 5
done
