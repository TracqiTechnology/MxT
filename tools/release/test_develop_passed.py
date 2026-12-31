"""python3 -m unittest discover -s tools/release"""
import unittest

from develop_passed import DEADLINE, NO_RUN_AFTER, NotPassed, wait

COMMIT = "a" * 40


def run(status="completed", conclusion="success", attempt=1, number=7, run_id=70):
    return {"id": run_id, "run_number": number, "run_attempt": attempt, "status": status,
            "conclusion": conclusion, "html_url": f"https://example.test/{run_id}"}


class GitHub:
    """Answers each poll of a workflow with its next list of runs, and the last one from then on."""

    def __init__(self, tests, cars=([run()],)):
        self.answers = {"pull-request.yml": list(tests), "real-files.yml": list(cars)}
        self.reruns, self.now, self.asked = [], 0, []

    def __call__(self, path, method="GET"):
        if method == "POST":
            self.reruns.append(path)
            return {}
        self.asked.append(path)
        answers = self.answers[path.split("/workflows/")[1].split("/")[0]]
        return {"workflow_runs": answers.pop(0) if len(answers) > 1 else answers[0]}

    def sleep(self, seconds):
        self.now += seconds

    def wait(self):
        wait(COMMIT, "owner/repo", api=self, clock=lambda: self.now, sleep=self.sleep, say=lambda text: None)


class DevelopPassed(unittest.TestCase):
    def test_returns_at_once_when_both_runs_passed(self):
        github = GitHub([[run()]])
        github.wait()
        self.assertEqual(0, github.now)
        self.assertEqual([], github.reruns)
        for path in github.asked:
            self.assertIn(f"head_sha={COMMIT}&event=push&branch=develop", path)

    def test_waits_for_a_run_that_is_queued_and_then_running(self):
        github = GitHub([[run("queued", None)], [run("in_progress", None)], [run()]])
        github.wait()
        self.assertEqual(120, github.now)

    def test_a_failure_of_either_run_stops_the_beta_and_is_not_repeated(self):
        for github in (GitHub([[run(conclusion="failure")]]), GitHub([[run()]], cars=([run(conclusion="failure")],))):
            with self.assertRaisesRegex(NotPassed, "failure on aaaaaaaa: https://example.test/70"):
                github.wait()
            self.assertEqual([], github.reruns)

    def test_an_overtaken_run_is_started_again_once(self):
        cancelled = [run(conclusion="cancelled")]
        github = GitHub([cancelled, cancelled, [run("in_progress", None, attempt=2)], [run(attempt=2)]])
        github.wait()
        self.assertEqual(["repos/owner/repo/actions/runs/70/rerun"], github.reruns)

    def test_a_run_that_is_cancelled_again_stops_the_beta(self):
        github = GitHub([[run(conclusion="cancelled")], [run(conclusion="cancelled", attempt=2)]])
        with self.assertRaisesRegex(NotPassed, "cancelled"):
            github.wait()
        self.assertEqual(1, len(github.reruns))

    def test_the_newest_run_of_a_commit_counts(self):
        GitHub([[run(conclusion="failure", number=7), run(number=8, run_id=80)]]).wait()

    def test_a_commit_without_a_run_is_refused_after_ten_minutes(self):
        github = GitHub([[]])
        with self.assertRaisesRegex(NotPassed, "no run for aaaaaaaa"):
            github.wait()
        self.assertEqual(NO_RUN_AFTER, github.now)

    def test_gives_up_at_the_deadline(self):
        github = GitHub([[run("queued", None)]])
        with self.assertRaisesRegex(NotPassed, "Out of time.*queued"):
            github.wait()
        self.assertEqual(DEADLINE, github.now)


if __name__ == "__main__":
    unittest.main()
