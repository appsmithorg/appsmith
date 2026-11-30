"use strict";

// Shared logic for the single required `ci/merge-gate` status.
//
// The gate is written on a PR's HEAD commit SHA and reflects whether the
// checks that actually apply to that PR type are green:
//   - internal PR: `qc-result` AND `perform-test / ci-test-result`
//   - internal PR whose changed files are all docs-only: `qc-result` alone
//   - fork PR:     `external-ci-result` AND the approved Cypress result
//                  (persisted as the `ci/fork-cypress-full` commit status,
//                  which is `success` only for a green full `@tag.All` run)
//   - in a repository listed in HELM_PARITY_REPOS, a PR that changes the Helm
//     chart also needs `helm-ce-parity` (see helmParityRule)
//
// It is invoked from two places so exactly one writes per PR:
//   - merge-gate.yml (workflow_run) — recomputes on every completion / rerun
//     start of the feeding workflows; owns internal PRs and recomputes the fork
//     credential-free side.
//   - build-client-server.yml (/approve-ci dispatch) — persists ci/fork-cypress-full
//     and writes the gate for fork PRs, where the approved head SHA is known.
//
// Fail-closed everywhere: anything not proven green (skipped, neutral, missing,
// in-flight) maps to `pending`, never `success`.

const GATE = "ci/merge-gate";
// The context name carries the full-suite rule. Statuses under the earlier
// `ci/fork-cypress` context could record a one-spec limited run as success, so
// the gate does not read them; a fork PR approved under the old rule needs a
// new `/approve-ci` run.
const FORK_CYPRESS = "ci/fork-cypress-full";

// Feeding workflow name -> the check-run context it produces. Used to force an
// input to `pending` while that workflow is re-running (workflow_run
// `in_progress`), so an earlier success cannot linger during a rerun.
const WORKFLOW_TO_CHECK = {
  "Quality checks": "qc-result",
  "PR Automation test suite": "perform-test / ci-test-result",
  "External PR credential-free validation": "external-ci-result",
  "Helm chart matches CE": "helm-ce-parity",
};

// The Helm chart in `deploy/helm` is owned by CE and must stay identical in EE.
// appsmith-ee runs `helm-ce-parity` (helm-ce-parity.yml) only on PRs that
// change the chart, so the gate requires that check only for those PRs.
// appsmithorg/appsmith has no such workflow and is not listed.
const HELM_PARITY_REPOS = new Set(["appsmith-ee"]);
const HELM_PARITY_CHECK = "helm-ce-parity";
const HELM_CHART_DIR = "deploy/helm/";
// A workflow `paths` filter reads only the first 300 changed files of a PR
// (GitHub docs, "Workflow syntax": "Diffs are limited to 300 files"). At or above
// this count, the gate cannot know whether helm-ce-parity was triggered.
const PATHS_FILTER_MAX_FILES = 300;

// Paths whose changes cannot affect runtime behaviour. An internal PR that
// touches only these is gated on Quality checks alone; Cypress is not required.
// `.github/**` is deliberately absent: a workflow-only PR would otherwise merge
// with no CI signal at all.
const DOCS_DIRS = ["docs/", "contributions/", ".cursor/", ".claude/"];
const DOCS_EXTENSIONS = [".md", ".mdc"];
const NOT_DOCS_DIRS = ["app/", "deploy/"];

// pulls.listFiles returns at most this many files. A listing at the cap may be
// incomplete, so it is never trusted to prove a PR docs-only.
const MAX_LISTED_FILES = 3000;

function isDocsPath(path) {
  if (typeof path !== "string" || path === "" || path.split("/").includes("..")) return false;
  if (DOCS_DIRS.some((dir) => path.startsWith(dir))) return true;
  if (NOT_DOCS_DIRS.some((dir) => path.startsWith(dir))) return false;
  return DOCS_EXTENSIONS.some((ext) => path.endsWith(ext));
}

// A listing counts as read in full only when it is non-empty, below the API
// cap, and agrees with `expectedCount`, the PR's own `changed_files`.
function isCompleteListing({ files, expectedCount }) {
  const list = files || [];
  if (list.length === 0 || list.length >= MAX_LISTED_FILES) return false;
  return Number.isInteger(expectedCount) && expectedCount === list.length;
}

// Pure decision over a PR's file listing.
// Fail-closed: a listing that is not read in full is not docs-only.
function isDocsOnlyChange({ files, expectedCount }) {
  if (!isCompleteListing({ files, expectedCount })) return false;
  return files.every(
    (f) =>
      f &&
      isDocsPath(f.filename) &&
      (f.previous_filename == null || isDocsPath(f.previous_filename)),
  );
}

// Pure decision over a PR's file listing: how the gate treats helm-ce-parity.
// A chart change adds, changes, deletes, or renames a file under `deploy/helm/`.
//   - "required": a chart change in a listing read in full, below the `paths`
//     filter limit. The workflow is certain to run, so the gate waits for it.
//   - "none": a listing read in full with no chart change.
//   - "if-run": the gate cannot tell whether the workflow was triggered: the
//     listing is not read in full, or a chart change sits in a PR at or above
//     the `paths` filter limit. The check's result counts only if it exists, so
//     the gate never waits on a check that will not run.
function helmParityRule({ files, expectedCount }) {
  if (!isCompleteListing({ files, expectedCount })) return "if-run";
  const chartChange = files.some(
    (f) =>
      f &&
      [f.filename, f.previous_filename].some(
        (path) => typeof path === "string" && path.startsWith(HELM_CHART_DIR),
      ),
  );
  if (!chartChange) return "none";
  return files.length < PATHS_FILTER_MAX_FILES ? "required" : "if-run";
}

// A deleted fork leaves head.repo === null; treat a missing head.repo as a fork.
function isFork(pr, owner, repo) {
  return !pr.head.repo || pr.head.repo.full_name !== `${owner}/${repo}`;
}

// Only gate open PRs that target `release` and whose current head is the SHA we
// are about to write on. This prevents stale writes (head advanced) and reuse
// of results from a different merge commit after a base retarget.
function isGatable(pr, sha) {
  return Boolean(
    pr &&
      pr.state === "open" &&
      pr.base &&
      pr.base.ref === "release" &&
      pr.head &&
      pr.head.sha === sha,
  );
}

function latestChecks(checkRuns) {
  const map = new Map();
  const ts = (c) => new Date(c.started_at || c.completed_at || 0).getTime();
  for (const c of checkRuns) {
    const prev = map.get(c.name);
    if (!prev || ts(c) >= ts(prev)) map.set(c.name, c);
  }
  return map;
}

// listCommitStatusesForRef returns newest-first, so the first per context wins.
function latestStatuses(statuses) {
  const map = new Map();
  for (const s of statuses) if (!map.has(s.context)) map.set(s.context, s);
  return map;
}

// Pure decision so it can be unit-tested without the API.
// `helmParity` is a helmParityRule result; anything else means "none".
function decide({ fork, docsOnly, helmParity, checkRuns, statuses, pendingChecks, forkCypressState }) {
  const checksByName = latestChecks(checkRuns || []);
  const statusesByCtx = latestStatuses(statuses || []);
  const forced = pendingChecks || new Set();

  const checkOutcome = (name) => {
    if (forced.has(name)) return "pending";
    const c = checksByName.get(name);
    if (!c || c.status !== "completed") return "pending";
    if (c.conclusion === "success") return "success";
    // skipped / neutral are NOT a pass — keep the gate closed.
    if (c.conclusion === "skipped" || c.conclusion === "neutral") return "pending";
    return "failure";
  };
  const statusOutcome = (ctx, override) => {
    if (override) return override;
    const s = statusesByCtx.get(ctx);
    if (!s) return "pending";
    if (s.state === "success") return "success";
    if (s.state === "pending") return "pending";
    return "failure";
  };

  const parts = fork
    ? [
        ["external-ci-result", checkOutcome("external-ci-result")],
        ["approved Cypress", statusOutcome(FORK_CYPRESS, forkCypressState)],
      ]
    : docsOnly
      ? [["qc-result", checkOutcome("qc-result")]]
      : [
          ["qc-result", checkOutcome("qc-result")],
          ["perform-test / ci-test-result", checkOutcome("perform-test / ci-test-result")],
        ];
  const helmRequired =
    helmParity === "required" ||
    (helmParity === "if-run" && (checksByName.has(HELM_PARITY_CHECK) || forced.has(HELM_PARITY_CHECK)));
  if (helmRequired) parts.push([HELM_PARITY_CHECK, checkOutcome(HELM_PARITY_CHECK)]);

  const failed = parts.filter(([, v]) => v === "failure").map(([k]) => k);
  const pending = parts.filter(([, v]) => v === "pending").map(([k]) => k);

  if (failed.length) {
    return { state: "failure", description: `Failed: ${failed.join(", ")}`.slice(0, 140) };
  }
  if (pending.length) {
    return { state: "pending", description: `Waiting: ${pending.join(", ")}`.slice(0, 140) };
  }
  const passed = fork
    ? "Credential-free + approved Cypress passed"
    : docsOnly
      ? "Quality checks passed; Cypress not required for a docs-only change"
      : "Quality checks + Cypress passed";
  return {
    state: "success",
    description: (helmRequired ? `${passed}; Helm chart matches CE` : passed).slice(0, 140),
  };
}

// Only a full-suite run satisfies the fork gate. `/approve-ci tags=...` narrows
// the suite, and `/ci-test-limit` runs `limited-tests.txt`; a green result from
// either is reported but never counts as "approved Cypress passed".
const FULL_SUITE_TAG = "@tag.All";

// Exactly one of the three fork Cypress result jobs runs per invocation; 0 or
// >1 is unexpected and fails closed. A green run that is not the full suite
// leaves the gate pending.
function forkCypressVerdict({ limited, full, existing, tags, spec } = {}) {
  const ran = [limited, full, existing].filter((r) => r && r !== "skipped");
  if (ran.length !== 1 || ran[0] !== "success") {
    return { state: "failure", description: "Approved Cypress not green" };
  }
  if (full !== "success" || tags !== FULL_SUITE_TAG || spec) {
    return {
      state: "pending",
      description: "Partial Cypress run passed; the full @tag.All suite is required",
    };
  }
  return { state: "success", description: "Full Cypress suite (@tag.All) passed" };
}

// Resolve the unique open PR whose head is `sha`. No arbitrary fallback: a
// non-unique / no match returns null so we never gate the wrong PR.
async function resolvePr({ github, owner, repo, sha, workflowRun }) {
  const uniqueBySha = (arr) => {
    const m = (arr || []).filter((p) => p.head && p.head.sha === sha);
    return m.length === 1 ? m[0] : null;
  };

  // 1) Same-repo PRs are attached to the run.
  const fromRun = uniqueBySha(workflowRun && workflowRun.pull_requests);
  if (fromRun) {
    return (await github.rest.pulls.get({ owner, repo, pull_number: fromRun.number })).data;
  }

  // 2) Fork PRs: workflow_run.pull_requests is empty, so query by head owner:branch.
  const headOwner =
    workflowRun &&
    workflowRun.head_repository &&
    workflowRun.head_repository.owner &&
    workflowRun.head_repository.owner.login;
  const headBranch = workflowRun && workflowRun.head_branch;
  if (headOwner && headBranch) {
    const list = await github.paginate(github.rest.pulls.list, {
      owner,
      repo,
      state: "open",
      head: `${headOwner}:${headBranch}`,
      per_page: 100,
    });
    const m = uniqueBySha(list);
    if (m) return m;
  }

  // 3) Last resort: commit association, exact single SHA match only.
  const assoc = await github.paginate(github.rest.repos.listPullRequestsAssociatedWithCommit, {
    owner,
    repo,
    commit_sha: sha,
    per_page: 100,
  });
  return uniqueBySha(assoc);
}

async function readRef({ github, owner, repo, sha }) {
  const checkRuns = await github.paginate(github.rest.checks.listForRef, {
    owner,
    repo,
    ref: sha,
    per_page: 100,
  });
  const statuses = await github.paginate(github.rest.repos.listCommitStatusesForRef, {
    owner,
    repo,
    ref: sha,
    per_page: 100,
  });
  return { checkRuns, statuses };
}

// Lists the PR's changed files through the API (never a checkout of the PR)
// and reports whether every one of them is docs-only and whether any of them
// is in the Helm chart. Only `pulls.get` returns `changed_files`; a PR resolved
// through `pulls.list` or the commit association lacks it, so it is fetched
// here. An API error reads as not docs-only, so the gate falls back to
// requiring Cypress, and as helm rule "if-run".
async function readChangedFiles({ github, core, owner, repo, pr }) {
  try {
    let expectedCount = pr.changed_files;
    if (!Number.isInteger(expectedCount)) {
      expectedCount = (await github.rest.pulls.get({ owner, repo, pull_number: pr.number })).data
        .changed_files;
    }
    const files = await github.paginate(github.rest.pulls.listFiles, {
      owner,
      repo,
      pull_number: pr.number,
      per_page: 100,
    });
    return {
      docsOnly: isDocsOnlyChange({ files, expectedCount }),
      helmParity: helmParityRule({ files, expectedCount }),
    };
  } catch (err) {
    if (core && core.warning) {
      core.warning(
        `Could not list files for PR #${pr.number} (${err.message}); requiring Cypress, and helm-ce-parity only if it ran.`,
      );
    }
    return { docsOnly: false, helmParity: "if-run" };
  }
}

async function writeGate({ github, owner, repo, sha, state, description, runUrl }) {
  await github.rest.repos.createCommitStatus({
    owner,
    repo,
    sha,
    state,
    context: GATE,
    description,
    target_url: runUrl,
  });
}

async function publishForkCypress({ github, owner, repo, sha, run, runUrl }) {
  const { state, description } = forkCypressVerdict(run);
  await github.rest.repos.createCommitStatus({
    owner,
    repo,
    sha,
    state,
    context: FORK_CYPRESS,
    description,
    target_url: runUrl,
  });
  return state;
}

// Caller supplies the resolved PR. Writes ci/merge-gate on `sha`.
async function evaluate({ github, core, owner, repo, sha, pr, pendingChecks, forkCypressState, runUrl }) {
  if (!isGatable(pr, sha)) {
    if (core && core.info) core.info(`PR not gatable for ${sha} (open + base=release + head==sha); skipping.`);
    return null;
  }
  const fork = isFork(pr, owner, repo);
  const helmParityRepo = HELM_PARITY_REPOS.has(repo);
  const changed =
    !fork || helmParityRepo
      ? await readChangedFiles({ github, core, owner, repo, pr })
      : { docsOnly: false, helmParity: "none" };
  const docsOnly = !fork && changed.docsOnly;
  const helmParity = helmParityRepo ? changed.helmParity : "none";
  const { checkRuns, statuses } = await readRef({ github, owner, repo, sha });
  const { state, description } = decide({
    fork,
    docsOnly,
    helmParity,
    checkRuns,
    statuses,
    pendingChecks,
    forkCypressState,
  });
  await writeGate({ github, owner, repo, sha, state, description, runUrl });
  if (core && core.info) {
    core.info(
      `ci/merge-gate=${state} on ${sha} (fork=${fork}, docsOnly=${docsOnly}, helmParity=${helmParity}) — ${description}`,
    );
  }
  return state;
}

module.exports = {
  GATE,
  FORK_CYPRESS,
  WORKFLOW_TO_CHECK,
  MAX_LISTED_FILES,
  HELM_PARITY_REPOS,
  HELM_PARITY_CHECK,
  isFork,
  isGatable,
  isDocsPath,
  isDocsOnlyChange,
  PATHS_FILTER_MAX_FILES,
  helmParityRule,
  readChangedFiles,
  decide,
  FULL_SUITE_TAG,
  forkCypressVerdict,
  resolvePr,
  readRef,
  writeGate,
  publishForkCypress,
  evaluate,
};
