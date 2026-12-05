#!/usr/bin/env bash
set -Eeuo pipefail

report_dir="$RUNNER_TEMP/pca-capacity"
mkdir -p "$report_dir"
app=pca-capacity-app
db=pca-capacity-db
network=pca-capacity-network
image=pca-capacity:ci
measurer=
app_pid=
app_cgroup=
base=http://127.0.0.1:18080
db_password="$(openssl rand -hex 16)"

cleanup() {
    if [[ -n "$measurer" ]]; then kill "$measurer" 2>/dev/null || true; fi
    if docker inspect "$app" >/dev/null 2>&1; then
        docker inspect --format 'Running={{.State.Running}} OOMKilled={{.State.OOMKilled}} ExitCode={{.State.ExitCode}} RestartCount={{.RestartCount}}' "$app" | tee "$report_dir/final-container-state.txt"
        docker logs "$app" >"$report_dir/application.log" 2>&1 || true
        docker rm -f "$app" >/dev/null 2>&1 || true
    fi
    docker rm -f "$db" >/dev/null 2>&1 || true
    docker network rm "$network" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker build --tag "$image" .
docker network create "$network" >/dev/null
docker run -d --name "$db" --network "$network" --network-alias db \
    -e POSTGRES_USER=pca -e POSTGRES_DB=pca_capacity -e POSTGRES_PASSWORD="$db_password" \
    postgres:16 >/dev/null
for trial in $(seq 1 60); do
    if docker exec "$db" pg_isready -U pca -d pca_capacity >/dev/null; then break; fi
    sleep 1
done
docker exec "$db" pg_isready -U pca -d pca_capacity
query() { docker exec -i "$db" psql -XqtA -v ON_ERROR_STOP=1 -U pca -d pca_capacity "$@"; }

docker run -d --name "$app" --network "$network" --restart=no \
    --cpus=0.1 --memory=512m --memory-swap=512m \
    -p 127.0.0.1:18080:8080 \
    -e DB_URL=jdbc:postgresql://db:5432/pca_capacity -e DB_USERNAME=pca -e DB_PASSWORD="$db_password" \
    "$image" >/dev/null
unset db_password

app_pid="$(docker inspect --format '{{.State.Pid}}' "$app")"
app_cgroup="/sys/fs/cgroup$(awk -F: '$1=="0"{print $3}' "/proc/$app_pid/cgroup")"
cpu_limit="$(cat "$app_cgroup/cpu.max")"
memory_limit="$(cat "$app_cgroup/memory.max")"
swap_limit="$(cat "$app_cgroup/memory.swap.max")"
read -r quota period <<<"$cpu_limit"
[[ "$quota" != max && "$((quota * 10))" == "$period" ]]
[[ "$memory_limit" == 536870912 && "$swap_limit" == 0 ]]
printf 'cpu.max=%s memory.max=%s memory.swap.max=%s\n' "$cpu_limit" "$memory_limit" "$swap_limit" | tee "$report_dir/caps.txt"
printf 'timestamp_ns,cgroup_bytes,jvm_rss_kib\n' >"$report_dir/process-memory.csv"
(
    while [[ -r "$app_cgroup/memory.current" && -r "/proc/$app_pid/status" ]]; do
        group_usage="$(cat "$app_cgroup/memory.current" 2>/dev/null)" || break
        rss_kib="$(awk '$1=="VmRSS:" {print $2}' "/proc/$app_pid/status" 2>/dev/null)" || break
        if [[ -n "$rss_kib" ]]; then printf '%s,%s,%s\n' "$(date +%s%N)" "$group_usage" "$rss_kib"; fi
        sleep 0.25
    done
) >>"$report_dir/process-memory.csv" &
measurer=$!

boot_start=$SECONDS
deadline=$((SECONDS+480))
until curl --noproxy '*' -fsS --max-time 5 "$base/exam" >/dev/null 2>&1 \
    && query -c "SELECT COUNT(*) FROM mcq_batches WHERE name = '2028 A/L'" 2>/dev/null | grep -qx 1; do
    if [[ "$(docker inspect --format '{{.State.Running}}' "$app")" != true || "$SECONDS" -ge "$deadline" ]]; then
        echo 'Application failed to become ready within the 8-minute budget under the enforced limits.' | tee "$report_dir/startup-result.txt"
        exit 1
    fi
    sleep 3
done
printf 'Application ready in %s seconds\n' "$((SECONDS-boot_start))" | tee "$report_dir/startup-result.txt"

query <<'SQL'
WITH paper AS (
  INSERT INTO mcq_exams(
    name, slug, exam_year, exam_month, paper_drive_url, total_questions, options_per_question,
    sheet_type, open_at, close_at, result_release_at, publication_state,
    manual_close, results_published, allow_resubmission, duration_minutes, created_at, updated_at, version
  )
  VALUES (
    'Synthetic capacity paper', 'capacity-25', 2028, 'December', '', 25, 5,
    'ANSWER_SHEET', now() - interval '1 hour', now() + interval '3 hours', now() + interval '3 hours', 'PUBLISHED',
    false, false, false, 90, now(), now(), 0
  )
  RETURNING id
)
INSERT INTO mcq_answer_keys(exam_id, question_number, correct_option)
SELECT paper.id, question, (question%5)+1 FROM paper CROSS JOIN generate_series(1,25) AS q(question);
INSERT INTO mcq_exam_batches(exam_id, batch_name)
SELECT id, '2028 A/L' FROM mcq_exams WHERE slug = 'capacity-25';
SQL

failed=0
for students in 10 20 40; do
    began="$(date +%s%N)"
    if ! python3 docs/load-testing/capacity-ci.py "$students" | tee "$report_dir/http-$students.json"; then failed=1; fi
    ended="$(date +%s%N)"
    peak_since_boot="$(cat "$app_cgroup/memory.peak" 2>/dev/null || printf 'unavailable')"
    awk -F, -v from="$began" -v to="$ended" -v students="$students" -v cumulative="$peak_since_boot" '
      NR>1 && $1+0>=from && $1+0<=to {
        if($2>bytes) bytes=$2
        if($3>rss) rss=$3
        samples++
      }
      END {
        printf "students=%s samples=%d cgroup_sample_peak_bytes=%d jvm_sample_peak_rss_kib=%d cgroup_peak_since_boot_bytes=%s\n", students,samples,bytes,rss,cumulative
      }' "$report_dir/process-memory.csv" | tee "$report_dir/memory-$students.txt"
    if [[ -r "$app_cgroup/memory.events" ]]; then cat "$app_cgroup/memory.events" | tee "$report_dir/memory-events-$students.txt"; fi
    docker inspect --format 'Running={{.State.Running}} OOMKilled={{.State.OOMKilled}} ExitCode={{.State.ExitCode}} RestartCount={{.RestartCount}}' "$app" | tee "$report_dir/state-$students.txt"

    verification="$(query -v group="CAP$students%" <<'SQL'
WITH papers AS (
  SELECT s.id, s.status, s.final_snapshot_verified,
    count(a.question_number) AS answer_count,
    bool_and(a.selected_option = (a.question_number%5)+1) AS exact_answers
  FROM mcq_submissions s
  JOIN mcq_exams e ON e.id = s.exam_id
  LEFT JOIN mcq_submission_answers a ON a.submission_id = s.id
  WHERE e.slug = 'capacity-25' AND s.registration_id LIKE :'group'
  GROUP BY s.id
)
SELECT json_build_object(
  'papers',count(*),
  'submitted',count(*) FILTER(WHERE status='SUBMITTED'),
  'exactVerified',count(*) FILTER(WHERE status='SUBMITTED' AND final_snapshot_verified IS TRUE AND answer_count=25 AND exact_answers)
)
FROM papers;
SQL
)"
    printf '%s\n' "$verification" | tee "$report_dir/database-$students.json"
    if ! python3 -c 'import json,sys; data=json.load(sys.stdin); expected=int(sys.argv[1]); sys.exit(0 if all(v==expected for v in data.values()) else 1)' "$students" <<<"$verification"; then failed=1; fi
    if [[ "$(docker inspect --format '{{.State.Running}}' "$app")" != true ]]; then failed=1; break; fi
done
exit "$failed"
