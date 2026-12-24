# Product capacity and discovery lifecycle

2026-12-25 · Active

## Outcome and scope

Operator approved P0 after the 01:31–01:42 ICT incident: Product 2 vCPU/4 GiB, two minimum replicas, Hikari 15/5 with 3 s acquisition timeout, startup readiness, independent liveness, Eureka drain, CPU target 50%, 60 s out and 900 s in. Gateway scale-in 900 s only. No P1 sizing or load run. Preserve Gateway profile, 3-task maxima, maintenance state and operating lease. See [NFR](../../NFR.md) and [operator runbook](../../aws-cloudfront-runbook.md).

## Gates and recovery

- Check Singapore usage and quotas before CD. Other services at their maxima: 7.5 vCPU and 50 pool slots. Product maximum 3 × 2 vCPU; full Product rolling overlap 19.5 vCPU total vs quota 30. Require at least 150 unreserved PostgreSQL slots at startup (50 + 6 × 15 + 10 headroom). Old tasks remain until new tasks pass. No migration.
- Operator raised forecast ceiling to USD 180. At low traffic, prior USD 149.99 forecast plus at most 47 hours × (3.5 extra vCPU × 0.05056 + 5 GiB × 0.00553 + 0.005 public IP) × 1.10 ≈ USD 161. Check current gross spend; no extension or increase to scaling maxima.
- Test application, task revisions, lifecycle and Terraform mock plans. Merge after CI; build, dry-run and roll Product only via CD. Do not apply full Terraform while serving. Check live database capacity logs, ECS readiness, Eureka, public reads. Then align scaling policies and minimum under the shared lock. Preserve existing task counts above the minimum.
- On failure restore old scaling targets and cooldowns under lock, release lock, roll back CD to Product revision 20. Verify service health and CloudFront. The public smoke is not a capacity benchmark.
