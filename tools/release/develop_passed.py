#!/usr/bin/env python3
"""Wait until the tests that develop runs after a merge have passed on one commit.

    develop_passed.py <commit>

A beta is published from a commit only when these runs passed on it. Develop runs one test run at a
time and tests the merges that land meanwhile together, so the run of this commit can still be
waiting, or can have been cancelled because a newer merge overtook it. A cancelled run is started
again, once. A failed one is not: the beta then isn't published.
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import time

WORKFLOWS = ("pull-request.yml", "real-files.yml")
POLL = 60
# A push starts its runs within seconds.
NO_RUN_AFTER = 10 * 60
# The run before this commit's, this commit's own, and room for one that is started again.
DEADLINE = 180 * 60


class NotPassed(Exception):
    pass


def gh(path, method="GET"):
    """GitHub answers a poll with an error now and then; only a read is asked again."""
    for pause in ((5, 30, 120) if method == "GET" else ()):
        result = subprocess.run(["gh", "api", path], capture_output=True, text=True)
        if result.returncode == 0:
            return json.loads(result.stdout)
        time.sleep(pause)
    output = subprocess.run(["gh", "api", path, "--method", method], capture_output=True, text=True, check=True).stdout
    return json.loads(output) if output.strip() else {}


def newest_run(api, repo, workflow, commit):
    runs = api(f"repos/{repo}/actions/workflows/{workflow}/runs?head_sha={commit}&event=push&branch=develop")["workflow_runs"]
    return max(runs, key=lambda run: run["run_number"], default=None)


def wait(commit, repo, api=gh, clock=time.monotonic, sleep=time.sleep, say=print):
    start = clock()
    passed, started_again = set(), {}
    while True:
        waiting = []
        for workflow in WORKFLOWS:
            if workflow in passed:
                continue
            run = newest_run(api, repo, workflow, commit)
            if run is None:
                if clock() - start >= NO_RUN_AFTER:
                    raise NotPassed(f"{workflow} has no run for {commit[:8]}. Is it a commit that was pushed to develop?")
                waiting.append(f"{workflow}: no run yet")
            elif run["status"] != "completed":
                waiting.append(f"{workflow}: {run['status']}, {run['html_url']}")
            elif run["conclusion"] == "success":
                passed.add(workflow)
                say(f"{workflow} passed: {run['html_url']}")
            elif run["conclusion"] == "cancelled" and started_again.get(workflow, run["run_attempt"]) == run["run_attempt"]:
                # Right after the request GitHub still lists the cancelled attempt.
                if workflow not in started_again:
                    api(f"repos/{repo}/actions/runs/{run['id']}/rerun", "POST")
                    started_again[workflow] = run["run_attempt"]
                waiting.append(f"{workflow}: a newer merge overtook it, started again, {run['html_url']}")
            else:
                raise NotPassed(f"{workflow} ended as {run['conclusion']} on {commit[:8]}: {run['html_url']}")
        if not waiting:
            return
        if clock() - start >= DEADLINE:
            raise NotPassed("Out of time. " + "; ".join(waiting))
        say("Waiting. " + "; ".join(waiting))
        sleep(POLL)


def main():
    try:
        wait(sys.argv[1], os.environ["GITHUB_REPOSITORY"], say=lambda text: print(text, flush=True))
    except NotPassed as error:
        print(f"::error title=No beta::{error}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
