# Engine crosscheck

Run `python tools/crosscheck/crosscheck.py verify` and `./gradlew :core:crosscheck`
to replay the recorded engines. The Gradle task writes grouped verdicts to
`core/build/reports/crosscheck/summary.md` and `summary.json`.
Add `-PcrosscheckStrict` to fail on every PARTIAL or FAIL.

The task also writes `steps.json`: how every step compared and which script API the
emulator ran in it. The Atlas (Aidem-Media-DLL-Analysis, `ams.tracker --crosscheck`)
joins it to the methods found in the DLLs by SHA-256, to show which ones are tested
and which differ, per engine family.

To apply the same regression check as CI, use a separate checkout of the
results branch. From the repository root, run

```sh
git fetch origin benchmarks
git worktree add --detach ../rex-benchmarks origin/benchmarks
python tools/crosscheck/compare.py core/build/reports/crosscheck ../rex-benchmarks/dev/crosscheck
```

The comparison writes `changes.md` and `changes.json` beside the replay report.
Each case and engine ID counts once, even when the interpreter groups several
engines into one test. A previous PASS must still pass. Skipping or removing
that pair also fails CI, and so does a PARTIAL that matches fewer state checks than
before. Fewer matching return values only produce a warning. A changed number of checks in a PARTIAL is listed separately.

The first successful crosscheck on a push to main creates
`dev/crosscheck/baseline.json` and `history.json` on the benchmarks branch.
Later successful main pushes replace the baseline and append counts by engine
variant and commit. Pull requests and other branches only read the baseline.
Before removing or renaming a passing case, account for its old ID in the
baseline to avoid treating the removal as a regression.
