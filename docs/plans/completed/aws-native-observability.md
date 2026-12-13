# Execution Plan: AWS-native Observability

Date: 2026-12-11

## Status

Completed — code and local validation; AWS deployment not performed.

## Outcome

CloudWatch dashboards, maintenance-aware alarms and SNS configuration, JSON logs, and Application Signals/X-Ray telemetry for all nine Spring Boot services, with local proof of redaction and telemetry failure isolation.

## Context

The [native architecture proposal](../../architecture/aws-observability-native.md) depicts a two-service pilot; approved execution covers all nine Spring Boot services. The simulator is excluded from instrumentation. The detailed approved proposal is `local://aws-native-observability-plan.md`. [Engineering](../../engineering.md) prohibits logging credentials and sensitive URLs. The [AWS runbook](../../aws-cloudfront-runbook.md) records the restored API Gateway edge and fresh-deploy requirement.

## Scope

Code, Terraform with mock provider tests, and isolated local runtime checks. No AWS account calls, Terraform apply, ECR publish, workload start/stop on AWS, or live acceptance. No changes to API, database ownership, or provider acceptance gates.

## Approach

1. Pin and package ADOT and both collectors.
2. Filter traces and metrics over OTLP before the CloudWatch agent.
3. Wire the opt-in ECS sidecars, IAM, and immutable release evidence.
4. Enable JSON stdout and bounded audit attributes for nine applications.
5. Build the independent API probe and explicit serving/stopping/maintenance lifecycle records.
6. Provision dashboards and maintenance-aware alarms; retain existing diagnostic alarms.
7. Prove behavior through mocked Terraform, focused Python/Java tests, and isolated production-image OTLP smoke.

## Risks And Recovery

Collector failures must not break application startup or serving; never bypass redaction. Roll back via the existing immutable release workflow after explicit AWS authorization. Monitoring write errors must not prevent otherwise safe planned shutdown, and a lack of telemetry is not evidence of a healthy stack. Recalculate forecast and check quota before any future AWS session.

## Progress

- [x] Resolve Linux/amd64 collector digests and pin ADOT release checksum.
- [x] Implement privacy transform and CloudWatch agent configuration.
- [x] Wire ECS/IAM/release collector fingerprints and verify mocked task plans.
- [x] Enable JSON logging and audit fixtures.
- [x] Implement probe and lifecycle transitions.
- [x] Provision dashboard and mode-aware alarm resources in Terraform.
- [x] Run the isolated all-nine production-image OTLP smoke.

## Decisions

- Keep Application Signals with a separate OTLP sanitizer. No public OTLP ingress, no monitoring EC2, and no app startup dependency on collectors.
- Distinguish expected-up, safe stopping, and planned maintenance independently of HTTP status and lease expiration.
- Raise the sanitizer hard memory limit to 256 MiB after the 128 MiB container exited during the recovery smoke. Existing planned Fargate task memory tiers accommodate both 256 MiB collectors.

## Validation

- Terraform validate passed; 19 mocked cases passed. Existing Cloud Map `failure_threshold` deprecation warning remains.
- Operator and release checks: 59 Python tests passed; 17 container startup/wrapper and 4 Lambda metric tests passed.
- Java 21 in Docker: 97 focused Gateway regressions, eight servlet audit fixtures, and 11 Identity password endpoint tests passed.
- Built both pinned collectors. OTel Collector configuration validates. The real CloudWatch agent starts and binds only the HTTP OTLP listener `127.0.0.1:4316` in a network-isolated container using fixture-only credentials. This is not live ingestion proof.
- Mocked API Gateway dashboard JSON rendered to an inspected 11-widget layout; no AWS console validation.
- `python3 infra/aws/observability/smoke.py --services all` passed: nine services produced traces and Application Signals metrics at a real local OTLP sink; the simulator emitted neither. Gateway → Product returned HTTP 200 during collector outage and after recovery. Shared `requestId`, `trace_id`, and client → server span parentage were verified. Privacy sentinels were absent from exported telemetry and diagnostics while the fixture span and metric value survived.
- Follow-up proof excludes synthetic fixture spans and datapoints from nine-service coverage and requires real, timestamped Application Signals RED datapoints and traces after collector recovery. The isolated smoke passed with this stricter gate.
- Live AWS validation requires separate authorization.

## Result

Ready for review and a separately authorized rollout. Before enabling, refresh cost and quota estimates and verify regional Application Signals enrollment and SNS subscription. AWS ingestion, IAM behavior, alarm evaluation and SNS delivery still need live acceptance.
