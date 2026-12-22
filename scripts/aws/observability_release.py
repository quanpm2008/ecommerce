"""Canonical immutable collector image identity for deployment and restart receipts."""
from __future__ import annotations

import re

from operations import require

KINDS = {"sanitizer", "cwagent"}


def collector_images(outputs):
    config = outputs["observability"]
    require(isinstance(config.get("enabled"), bool), "invalid observability enablement")
    if not config["enabled"]:
        return {}
    repositories = config.get("image_repositories")
    digests = config.get("image_digests")
    require(isinstance(repositories, dict) and set(repositories) == KINDS
            and isinstance(digests, dict) and set(digests) == KINDS,
            "missing immutable observability collector images")
    prefix = f"{outputs['aws_account_id']}.dkr.ecr.{outputs['region']}.amazonaws.com/ecommerce/cloud-course/observability-"
    for kind in KINDS:
        require(repositories[kind] == prefix + kind, f"observability repository mismatch: {kind}")
        digest = digests[kind]
        require(isinstance(digest, str) and re.fullmatch(r"sha256:[0-9a-f]{64}", digest),
                f"invalid immutable observability image digest: {kind}")
    return {kind: {"repository": repositories[kind], "digest": digests[kind]} for kind in sorted(KINDS)}


def verify_collector_images(manifest, outputs):
    expected = collector_images(outputs)
    if expected:
        require(manifest.get("observability_images") == expected,
                "release manifest observability collector images do not match Terraform")
