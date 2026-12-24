# Redis for public reference data

2026-12-24 · Active

## Outcome and authority

[Performance guidance](../../NFR.md#2-yêu-cầu-hiệu-năng-performance) P-21e/P-26 permits short-lived reference caching. The operator approved Redis for visible categories (30 s maximum age, invalidate after commit) and versioned province/ward lists only. PostgreSQL remains authoritative. Never cache permissions, seller state, addresses, price, inventory, orders or payments. This does not address the old catalog seller fan-out.

## Rollout and recovery

- Test both service paths with and without Redis, including failures, and verify the Terraform plan. Keep Redis off by default. Check current gross AWS usage plus remaining forecast, overlap, cache lifetime and cleanup against USD 150 before provisioning. Do not extend the operating lease.
- Use private ElastiCache Redis OSS with TLS and per-service credentials. Preserve current ECS configuration and digests; review the plan under the environment lock, reject unrelated changes. Deliver tested images via the existing main build and Discord plan. The operator confirms. Verify cache hits, invalidation, DB fallback, task health and public API responses.
- To roll back, restore both previous task revisions and verify health before removing Redis and its credentials. No database migration. Remove the cache at project shutdown; scaling ECS to zero does not stop ElastiCache charges.
