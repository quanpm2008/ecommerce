# Gateway startup and public catalog capacity

2026-12-25 · Active until the AWS rollout is verified.

## Outcome and authority

Operator approved 60 s ALB slow start, startup warm-up, 1 vCPU Gateway (2 GiB task, unchanged 1–3 scaling), shop display names in Redis for at most 60 s and 5 s in-process availability on public cards only. This extends [reference caching](redis-reference-data.md) only for display names. Keep [G-06](../../requirements/catalog.md#g-06) live. No stale reads for detail inventory, checkout, prices or authorization.

## Rollout and recovery

- Verify Gateway readiness/liveness, Product hits/misses and failure paths, Terraform mock plans and CD tests. Build on main. Review `catalog-warmup` dry-run: Product then Gateway only; operator approved Product V11 (three indexes), no other migrations.
- Under the environment lock change only Product ACL and Gateway target slow start, not maintenance or task counts. No full Terraform apply while serving. Preserve existing root health checks across revisions. Release lock before CD. Verify Redis user active and target attributes before rolling images.
- Check ECS steady state, health, CloudFront reads, live seller checks and reduced downstream calls. Keep existing Gateway profile. No write load. A capacity run on `gateway-load-test` does not verify NFR-SCAL-03.
- On failure roll back task definitions through CD, then under lock restore previous category-only Redis ACL and zero slow start. V11 indexes remain. Do not extend lease. Singapore incremental CPU cost = USD 0.02528/task-hour. Keep monitoring against USD 150; stop before the earlier of the live lease and the runbook deadline.
