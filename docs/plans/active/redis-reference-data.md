# Redis for public reference data

2026-12-24 · Active

## Outcome and authority

[Performance guidance](../../NFR.md#2-yêu-cầu-hiệu-năng-performance) P-21e/P-26 permits short-lived reference caching. The operator approved Redis for visible categories (30 s maximum age, invalidate after commit) and versioned province/ward lists only. PostgreSQL remains authoritative. Never cache permissions, seller state, addresses, price, inventory, orders or payments. This does not address the old catalog seller fan-out.

## Rollout and recovery

- 24/12: Operator approved a Redis-only CD rollout, pinning the running `9d56d8d` images without V11. Restore Identity :20 and Product :18 on failure. Private Terraform input: `.terraform/operator-redis.TydKeq/redis.tfvars.json` with the CloudFront profile. Target only the cache, security rules and two execution policies; no maintenance or application service changes.
- Low-traffic forecast USD 148.65: USD 81.46 through Dec 23 UTC plus (67 h × 0.512 compute + 4 days × 5.30 monitoring/storage/edge + 1 overlap + 77 h × 0.024 cache allowance) × 1.10 + 3 frontend. Includes the full current UTC day instead of partial billing. Remove Redis before 27/12 01:19 Vietnam time; do not extend the lease.

- Test both service paths with and without Redis, including failures, and verify the Terraform plan. Keep Redis off by default. Check current gross AWS usage plus remaining forecast, overlap, cache lifetime and cleanup against USD 150 before provisioning. Do not extend the operating lease.
- Use private ElastiCache Redis OSS with TLS and per-service credentials. Preserve current ECS configuration and digests; review the plan under the environment lock, reject unrelated changes. Deliver tested images via the existing main build and Discord plan. The operator confirms. Verify cache hits, invalidation, DB fallback, task health and public API responses.
- To roll back, restore both previous task revisions and verify health before removing Redis and its credentials. No database migration. Remove the cache at project shutdown; scaling ECS to zero does not stop ElastiCache charges.
