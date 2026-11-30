# Load-test results

One JSON file per run, written by the k6 script's `handleSummary` (`<UTC date-time>-<test>-<rps>rps.json`): the run's
config, the achieved rate, failed thresholds and all k6 metrics. No URL or secrets in them.
Committed as evidence for the numbers in [docs/performance.md](../../docs/performance.md): only real runs against the
VM belong here (not runs against a laptop or a fake API).
