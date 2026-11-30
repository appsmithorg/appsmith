# CI workflows

The workflow files in this directory are the source of truth for what runs and when.
Each one is named for what it does, and its `on:` block states its triggers.

This README covers only what you cannot infer from the YAML: how to trigger CI by hand.

## Docker configuration and Caddy route tests

The `Caddy route tests` workflow can be run manually from Actions. It includes
the data-only configuration loader and startup/service-restart boundary tests,
shell checks, Docker configuration defaults, and Caddy routing tests. The loader
tests use isolated fixtures without starting Appsmith's databases.

## Running Cypress on a PR

1. Keep the `## Automation` section from the PR template in your PR description, and
   fill in the tags:

   ```
   /ok-to-test tags="@tag.All"
   ```

2. Add the `ok-to-test` label to the PR.

Results are written back into the PR description under "Cypress test results", and
reported as the `PR Automation test suite / perform-test / ci-test-result` check.

Notes:

- Pushing new commits cancels the in-flight run and retests the new HEAD.
- Remove the `ok-to-test` label to stop tests running on each push.
- Remove and re-add the label to re-run against the same commit.
- Do not edit the auto-generated "Cypress test results" block. The workflow rewrites
  it, and corrupting it disrupts the CI result for the PR.
- Add any other labels *before* `ok-to-test`. Adding a label afterwards resets results.

### Commenting `/ok-to-test` does nothing

The comment-triggered version of this command was retired in March 2024. Commenting it
gets you a bot reply saying the method is defunct. Use the PR body and the label, as
above.

### Docs-only internal PRs do not need Cypress

For a PR from a branch in this repository, `ci/merge-gate` lists the changed files
through the GitHub API. When every changed file, and the old name of every renamed
file, matches one of these patterns, the gate passes from Quality checks alone and its
description says that Cypress was not required:

- `docs/**`
- `contributions/**`
- `.cursor/**`
- `.claude/**`
- `*.md` and `*.mdc` outside `app/` and `deploy/`

Any other file, including a workflow file under `.github/workflows/`, needs the full
gate: the `ok-to-test` label and a green Cypress run. Fork PRs are not classified this
way; they keep the credential-free validation and approved Cypress requirements. The
approved Cypress requirement is a green full-suite (`@tag.All`) `/approve-ci` run. The
decision lives in
`scripts/merge-gate.js`; its unit tests run with
`find .github/workflows/scripts -name '*.test.js' -exec node --test {} +` and in the `ci-scripts-tests` job
of Quality checks.

### Helm chart PRs in appsmith-ee need `helm-ce-parity`

In appsmithorg/appsmith-ee, `ci/merge-gate` also requires the `helm-ce-parity` check
when a PR adds, changes, deletes, or renames a file under `deploy/helm/`. The "Helm
chart matches CE" workflow runs that check only on those PRs. It fails when the PR's
chart differs from `deploy/helm` on appsmithorg/appsmith `release`. Make chart changes
in appsmithorg/appsmith, and the hourly sync carries them into EE.

A `paths` filter reads the first 3,000 changed files of a PR, and the gate reads up to
3,000 through the API. So for every PR whose file list the gate reads in full, the
workflow runs when the chart changes, and the gate waits for it. When the gate cannot
read the full list, because of an API error or 3,000 or more changed files, the check
counts only if it ran. The gate never waits on a check that will not start.

### Fork PRs cannot run Cypress this way

GitHub gives workflows on pull requests from forks a read-only token and no access to
secrets, regardless of the `permissions:` block. The `ok-to-test` label path therefore
cannot work for external contributions, and the run fails when it tries to write test
status back to the PR.

## Expressions in workflow scripts

Do not write `${{ }}` inside a `run:` body or a `github-script` `script:`. Bind the
value to a step-level `env:` key and read the quoted variable:

```yaml
- env:
    COMMIT_MESSAGE: ${{ github.event.commits[0].message }}
  run: echo "${COMMIT_MESSAGE%%$'\n'*}"
```

Cut large values with Bash parameter expansion, as above, not with a pipe into `head`.
Jobs that use `shell: bash` run with `-o pipefail`. `head` exits after the first line,
so a value larger than the pipe buffer makes the writer fail with SIGPIPE, and the step
fails.

Do not pass `toJSON(github)` or `toJSON(github.event)` to a step. Read single fields,
or the event file at `$GITHUB_EVENT_PATH`.

The `workflow-expressions` job in Quality checks and in External PR credential-free
validation enforces both rules. Many workflows still have old expressions in `run:`
bodies, so it checks only the lines a pull request adds. Run it locally with:

```bash
python3 .github/workflows/scripts/check-workflow-expressions.py --base origin/release
```

## Slash commands

These are still comment-triggered. They dispatch through a GitHub App and require write
access on the repository, so they work on fork PRs.

| Command | What it does |
| --- | --- |
| `/build-deploy-preview` | Builds an image and deploys a preview environment |
| `/test-pw` | Runs the Playwright suite |
| `/approve-ci` | On a fork PR, builds the approved commit and runs the full Cypress suite (`@tag.All`). `tags=` narrows the run, but only a green `@tag.All` run satisfies `ci/merge-gate` |
| `/ci-test-limit` | Runs a limited Cypress set. Never satisfies `ci/merge-gate` |

Configured in [ok-to-test.yml](ok-to-test.yml).
