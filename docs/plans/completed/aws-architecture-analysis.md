# Execution Plan: AS-IS AWS Architecture Analysis

Date: 2026-12-03

## Status

Completed

## Outcome

Create the architecture report, source-evidence matrix, editable AWS Draw.io diagram with SVG export, and application/request/deployment Mermaid diagrams requested in `local://paste-1.md`, under `docs/architecture/`.

## Context

Authority: the user's supplied request and installed `aws-architecture-diagram` skill, plus the follow-up request to use `cathrynlavery/diagram-design` (installed Codex global v2.6, registration verified). Repository workflow: `docs/WORKFLOW.md`. Existing ALB design/progress: `docs/plans/active/aws-ec2-terraform.md`. Terraform/Compose/code, not the historical Caddy proposal, establish current implementation evidence.

## Scope

In scope: read architecture-relevant sources across all runtime modules, Docker/Compose, Terraform, tests and any existing CI; write only architecture documents/diagrams and this task plan. Distinguish VERIFIED (source/configuration), INFERRED and UNKNOWN. Configuration does not prove live AWS deployment.

Out of scope: application/infrastructure configuration edits, AWS CLI/account operations, resource provisioning, deployment, seed data, commits/pushes, or architecture redesign.

## Approach

1. Analyze application boundaries/flows and infrastructure/deployment independently, retaining file/line evidence.
2. Reconcile findings before generating the overall diagram/report; unsupported stages remain explicitly absent/unknown.
3. Produce native editable Draw.io XML using verified official AWS stencil identifiers; export a genuine SVG and inspect rendering.
4. Parse/validate Mermaid, XML, links and graph references; record observed proof and visual limits.

## Risks And Recovery

- Old plans/README may describe Caddy or future CI. Prefer actual current files and label conflicts.
- No frontend or live AWS evidence may be available; never invent deployed nodes, HA, Auto Scaling or a working pipeline.
- Draw.io Desktop is not on PATH. Establish a disposable rendering toolchain without installing global/system packages; disclose any export limitation rather than substitute fake icons.
- Generated artifacts can be removed/recreated independently; do not modify unrelated documentation or source.

## Progress

- [x] Complete application/security/data/background analysis.
- [x] Complete infrastructure/runtime/deployment evidence analysis.
- [x] Produce all requested artifacts and companion guide.
- [x] Validate syntax, evidence links and rendered diagram.

## Decisions

- 2026-12-03: Technical audience; detailed report in Vietnamese, concise diagram labels. Live deployment is UNKNOWN unless independently evidenced; no AWS queries are authorized for this analysis.
- 2026-12-03: CI/CD diagram must show only implemented tooling and explicit missing automation, not the future workflow described in the deployment plan.
- 2026-12-03: Preserve the explicitly requested Mermaid sources and editable AWS Draw.io format. Apply diagram-design to the faithful technical overview and offline HTML companion: orthogonal routes, label clearance, no shadows, system fonts, native vector glyphs. Keep existing AWS glyph colors; leave the installed global style guide unchanged.
- 2026-12-03: Remove cross-cutting control-plane nodes from the runtime overview; retain their evidence in report/tooling view. Detailed Mermaid graphs require zoom and are not a single-slide overview.

## Validation

- Native diagrams.net renderer successfully loaded the Draw.io XML and returned an SVG export. Source contains 52 editable cells, 16 attached orthogonal edges and 15 rendered icon nodes; all graph parents/endpoints resolve. No raster image is embedded.
- `diagram-design/scripts/export_svg.py --system-fonts` produced the standalone SVG from the HTML companion; native SVG text fallback removes foreignObject/remote asset dependencies.
- `diagram-design/scripts/self_check.py --offline` passed; `scripts/verify_geometry.py` reported 0 findings.
- Artifact validator passed: 9 nonempty deliverables/companions, 151 relative links and file-line bounds, Draw.io graph structure, accessible vector SVG and all icon glyphs.
- Mermaid11 native `parse` and `render` passed for all three final `.mmd` sources. Browser captures inspected application, request/data and tooling views; their dense details require zoom.
- Visual inspection fixed a target label on a subnet heading, overlapping connector routes and a mount edge crossing a note. Native SVG export was regenerated and inspected after these fixes.
- Browser HTML proof: desktop3124px; mobile390px had document width390px, local scroller358px containing SVG3044px, and 0 external script/image/stylesheet assets. Computed fonts were Georgia title and Arial node labels.
- No application tests, Maven/Docker builds, Terraform commands or AWS calls ran: only documentation/diagram validation and rendering.

## Result

Created the seven requested artifacts plus an offline HTML preview and same-basename diagram guide under `docs/architecture/`. Report/evidence explicitly distinguish source VERIFIED, runtime INFERRED and live UNKNOWN. Highlighted maintenance503, checkout provider-session/SQS gate, Notification topic/payload mismatches, fresh-DB/bootstrap and release/observability gaps without changing application or deployment configuration. No commit/push or AWS mutation.
