# Product capacity and discovery lifecycle

2026-12-25 · Completed

## Outcome and scope

Operator approved P0 after the 01:31–01:42 ICT incident: Product 2 vCPU/4 GiB, two minimum replicas, Hikari 15/5 with 3 s acquisition timeout, startup readiness, independent liveness, Eureka drain, CPU target 50%, 60 s out and 900 s in. Gateway scale-in 900 s only. No P1 sizing or load run. Preserve Gateway profile, 3-task maxima, maintenance state and operating lease. See [NFR](../../NFR.md) and [operator runbook](../../aws-cloudfront-runbook.md).

## Verification

- [PR 36](https://github.com/quanpm2008/ecommerce/pull/36) passed CI. The ECS circuit breaker rejected :21 before admission; [CD rolled back](https://github.com/quanpm2008/ecommerce/actions/runs/51650973752) to :20. Reproduced Spring's early pool startup with `CONNECTION_TIMEOUT`. [PR 37](https://github.com/quanpm2008/ecommerce/pull/37) uses canonical environment keys. Local PostgreSQL 16 with the AWS base schema and pgvector: Hikari 15/5/3000, both probes UP, GET categories 200 after SIGTERM, graceful shutdown after 65 s.
- [CI](https://github.com/quanpm2008/ecommerce/actions/runs/51652201800), [build](https://github.com/quanpm2008/ecommerce/actions/runs/51653124067), [plan](https://github.com/quanpm2008/ecommerce/actions/runs/51653957112) and [CD](https://github.com/quanpm2008/ecommerce/actions/runs/51654214844) passed for the corrected release. Product :22 (`c715de1`), no migrations. CloudWatch: both tasks measured 181 − 3 − 2 − 4 = 172 nonreserved slots and announced UP after warm-up at 02:39:30 and 02:44:13 ICT.
- Applied the four reviewed tracking policies and Product minimum under the environment lock. Readback matched targets and cooldowns. At 02:44 ICT both Product tasks were HEALTHY, Gateway remained :20. Six public catalog reads returned 200. No forced AWS scale-in or load benchmark.
- Focused results: lifecycle 4/4, Terraform 21/21, CD 30/30. Operator tools 54/55: unrelated digest fixture still includes payment-simulator in a ten-service map.

## Gates and recovery

- Check Singapore usage and quotas before CD. Other services at their maxima: 7.5 vCPU and 50 pool slots. Product maximum 3 × 2 vCPU; full Product rolling overlap 19.5 vCPU total vs quota 30. Require at least 150 unreserved PostgreSQL slots at startup (50 + 6 × 15 + 10 headroom). Old tasks remain until new tasks pass. No migration.
- Operator raised forecast ceiling to USD 180. At low traffic, prior USD 149.99 forecast plus at most 47 hours × (3.5 extra vCPU × 0.05056 + 5 GiB × 0.00553 + 0.005 public IP) × 1.10 ≈ USD 161. Check current gross spend; no extension or increase to scaling maxima.
- Test application, task revisions, lifecycle and Terraform mock plans. Merge after CI; build, dry-run and roll Product only via CD. Do not apply full Terraform while serving. Check live database capacity logs, ECS readiness, Eureka, public reads. Then align scaling policies and minimum under the shared lock. Preserve existing task counts above the minimum.
- On failure restore old scaling targets and cooldowns under lock, release lock, roll back CD to Product revision 20. Verify service health and CloudFront. The public smoke is not a capacity benchmark.
