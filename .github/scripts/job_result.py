#!/usr/bin/env python3
"""Writes one job's result for the Discord message (notify_discord.py): results/<name>.json.

Usage: job_result.py <name> <outcome> [<project-dir>] [<image-outcome>]
  outcome        the main step's outcome: success | failure | cancelled | skipped (empty = skipped)
  project-dir    Maven project whose target/{surefire,failsafe}-reports/TEST-*.xml are counted (optional)
  image-outcome  outcome of the Docker image build step, if the job has one (optional)

Standard library only. Never fails the job: a missing or broken report only means fewer details.
"""
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET


def read_reports(project_dir):
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "time": 0.0}
    failed = []
    if not project_dir:
        return totals, failed, False
    files = sorted(glob.glob(os.path.join(project_dir, "target", "surefire-reports", "TEST-*.xml"))
                   + glob.glob(os.path.join(project_dir, "target", "failsafe-reports", "TEST-*.xml")))
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except (ET.ParseError, OSError):
            continue
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        for suite in suites:
            for key in ("tests", "failures", "errors", "skipped"):
                totals[key] += int(suite.get(key, "0") or 0)
            totals["time"] += float(suite.get("time", "0") or 0)
            for case in suite.findall("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    cls = (case.get("classname") or "").rsplit(".", 1)[-1]
                    failed.append(f"{cls}.{case.get('name')}")
    return totals, failed, bool(files)


def main():
    name = sys.argv[1]
    outcome = (sys.argv[2] if len(sys.argv) > 2 else "") or "skipped"
    project_dir = sys.argv[3] if len(sys.argv) > 3 else ""
    image_outcome = sys.argv[4] if len(sys.argv) > 4 else ""
    totals, failed, has_reports = read_reports(project_dir)
    status = outcome
    if outcome == "success" and image_outcome and image_outcome not in ("success", "skipped"):
        status = "failure"
    result = {
        "name": name,
        "status": status,
        "outcome": outcome,
        "image": image_outcome or None,
        "has_reports": has_reports,
        **totals,
        "failed_tests": failed[:20],
    }
    out_dir = os.environ.get("RESULTS_DIR", "results")
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, f"{name}.json"), "w", encoding="utf-8") as fh:
        json.dump(result, fh)
    print(json.dumps(result))


if __name__ == "__main__":
    main()
