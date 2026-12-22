# AWS-native observability rollout

## Status

Active — approved rollout on the existing Singapore API Gateway environment.

## Outcome

Deploy and verify the [locally validated release](../completed/aws-native-observability.md) for the nine Spring services without replacing the edge or retained data resources.

## Boundaries

- Keep API Gateway, internal ALB, database, Kafka volumes, credentials, and provider acceptance gates. CloudFront is not part of the rollout.
- Fixed window: at most four hours from first apply; reserve the final 15 minutes for safe stop, with no extension on retry. Keep maintenance until fresh provider proof; stop compute after verification or error.
- Forecast input USD 149, ceiling USD 150: USD 120 baseline, USD 6.493 estimated gross account spend to date, remaining ALB retention (~USD 8.8), 124 LCU hours (USD 0.992), USD 2 API allowance, USD 6.50 low-volume monitoring allowance and 10% incremental contingency. The monitoring allowance covers the dashboard, ten composite alarms/fifteen metric alarms, probe, incremental Fargate/ECR, logs and sampled traces through project end. This is a forecast, not a spending cap.

## Progress and proof

- [x] Renew SSO; verify account, 30 Fargate vCPU quota, confirmed SNS email subscription, query access to regional Application Signals, nine idle services, zero active tasks, stopped RDS/Kafka and HTTP 503 maintenance.
- [x] Pass the strengthened nine-service OTLP recovery proof and create clean detached release `74bc8122c4`.
- [x] Review saved monitoring plan. Only prior task revisions are replaced; ECS service and infrastructure identities are preserved with desired count zero. Kafka update is tags only.
- [x] Apply monitoring infrastructure with instrumentation off. Dashboard and 11 widgets retrieved from CloudWatch, four probe alarms `OK`, `Heartbeat=1` and Lambda logged maintenance.
- [x] Enable regional Application Signals via `start-discovery`; verify the service-linked role.
- [x] Publish the 10 application, one bootstrap and two collector images under immutable release `74bc8122c4`; fetch the manifest and apply the reviewed digest plan. Nine ECS services are instrumented in their task definitions.
- [x] Recover the expired first window without extending it. ECS remained at zero and the public gate returned HTTP 503. Kafka Compose shutdown failed because no runtime environment had been initialized. Under the deployment lock, verified no active ECS tasks, Docker containers or Kafka listener, then stopped Kafka EC2 and RDS and restored the maintenance record.
- [ ] Verify telemetry and probe/alarms in the newly requested fixed acceptance window. Reuse the immutable release, start RDS and Kafka concurrently, and stop compute after acceptance or error. Fresh estimated gross spend: USD 7.215; the original USD 149 forecast still fits after reducing remaining ALB retention to approximately USD 8.46.

Private snapshot, inputs, and receipts: `infra/environments/cloud-course/.terraform/operator-observability.Phb40M/`. No credential or token belongs in this plan.
