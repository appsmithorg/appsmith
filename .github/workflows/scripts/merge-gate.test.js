"use strict";

// Run with: find .github/workflows/scripts -name '*.test.js' -exec node --test {} +
const test = require("node:test");
const assert = require("node:assert/strict");

const gate = require("./merge-gate.js");

const completed = (name, conclusion) => ({
  name,
  status: "completed",
  conclusion,
  started_at: "2026-01-01T00:00:00Z",
});

const QC = "qc-result";
const CYPRESS = "perform-test / ci-test-result";

test.describe("isDocsPath", () => {
  const docs = [
    "docs/cloud-billing/README.md",
    "docs/images/diagram.png",
    "contributions/docs/setup.md",
    ".cursor/rules/backend.mdc",
    ".claude/settings.json",
    "README.md",
    "CONTRIBUTING.md",
    "AGENTS.md",
    ".github/workflows/README.md",
    "deploy-notes.md",
  ];
  for (const p of docs) {
    test(`${p} is docs`, () => assert.equal(gate.isDocsPath(p), true));
  }

  const notDocs = [
    "app/client/README.md",
    "app/server/AGENTS.md",
    "deploy/helm/README.md",
    "deploy/docker/README.md",
    ".github/workflows/merge-gate.yml",
    ".github/CODEOWNERS",
    "scripts/release.sh",
    "docs",
    "docsite/index.md.bak",
    "app/client/src/x.md.ts",
    "docs/../app/client/src/index.ts",
    "",
  ];
  for (const p of notDocs) {
    test(`${p || "<empty>"} is not docs`, () => assert.equal(gate.isDocsPath(p), false));
  }
});

test.describe("isDocsOnlyChange", () => {
  test("every file docs-only", () => {
    const files = [{ filename: "docs/a.md" }, { filename: "README.md" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: 2 }), true);
  });

  test("one non-docs file keeps the full gate", () => {
    const files = [{ filename: "docs/a.md" }, { filename: "app/client/src/x.ts" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: 2 }), false);
  });

  test("a rename out of app/ keeps the full gate", () => {
    const files = [{ filename: "docs/moved.md", previous_filename: "app/client/README.md" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: 1 }), false);
  });

  test("a rename within docs is docs-only", () => {
    const files = [{ filename: "docs/new.md", previous_filename: "docs/old.md" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: 1 }), true);
  });

  test("an empty file list keeps the full gate", () => {
    assert.equal(gate.isDocsOnlyChange({ files: [], expectedCount: 0 }), false);
  });

  test("a listing shorter than the PR's file count keeps the full gate", () => {
    const files = [{ filename: "docs/a.md" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: 2 }), false);
  });

  test("an unknown file count keeps the full gate", () => {
    const files = [{ filename: "docs/a.md" }];
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: undefined }), false);
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: null }), false);
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: "1" }), false);
  });

  test("a listing at the API cap keeps the full gate", () => {
    const files = Array.from({ length: gate.MAX_LISTED_FILES }, (_, i) => ({ filename: `docs/${i}.md` }));
    assert.equal(gate.isDocsOnlyChange({ files, expectedCount: files.length }), false);
  });
});

test.describe("decide: internal PR", () => {
  test("full gate waits on Cypress when it has not run", () => {
    const r = gate.decide({ fork: false, checkRuns: [completed(QC, "success")] });
    assert.equal(r.state, "pending");
    assert.match(r.description, /perform-test \/ ci-test-result/);
  });

  test("full gate passes when both checks are green", () => {
    const r = gate.decide({
      fork: false,
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success")],
    });
    assert.deepEqual(r, { state: "success", description: "Quality checks + Cypress passed" });
  });

  test("full gate fails on a red Cypress", () => {
    const r = gate.decide({
      fork: false,
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "failure")],
    });
    assert.equal(r.state, "failure");
  });

  test("skipped qc-result keeps the gate pending", () => {
    const r = gate.decide({ fork: false, checkRuns: [completed(QC, "skipped"), completed(CYPRESS, "success")] });
    assert.equal(r.state, "pending");
  });

  test("docs-only passes from qc-result alone and says Cypress was not required", () => {
    const r = gate.decide({ fork: false, docsOnly: true, checkRuns: [completed(QC, "success")] });
    assert.equal(r.state, "success");
    assert.match(r.description, /Cypress not required/);
    assert.ok(r.description.length <= 140);
  });

  test("docs-only still waits on qc-result", () => {
    const r = gate.decide({ fork: false, docsOnly: true, checkRuns: [] });
    assert.deepEqual(r, { state: "pending", description: "Waiting: qc-result" });
  });

  test("docs-only still fails on a red qc-result", () => {
    const r = gate.decide({ fork: false, docsOnly: true, checkRuns: [completed(QC, "failure")] });
    assert.deepEqual(r, { state: "failure", description: "Failed: qc-result" });
  });

  test("docs-only ignores a Cypress rerun that is forced pending", () => {
    const r = gate.decide({
      fork: false,
      docsOnly: true,
      checkRuns: [completed(QC, "success")],
      pendingChecks: new Set([CYPRESS]),
    });
    assert.equal(r.state, "success");
  });

  test("docs-only ignores a red Cypress run that was started by hand", () => {
    const r = gate.decide({
      fork: false,
      docsOnly: true,
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "failure")],
    });
    assert.equal(r.state, "success");
  });
});

test.describe("decide: fork PR", () => {
  test("docs-only does not relax the fork gate", () => {
    const r = gate.decide({
      fork: true,
      docsOnly: true,
      checkRuns: [completed("external-ci-result", "success")],
      statuses: [],
    });
    assert.deepEqual(r, { state: "pending", description: "Waiting: approved Cypress" });
  });

  test("fork gate passes with credential-free + approved Cypress", () => {
    const r = gate.decide({
      fork: true,
      checkRuns: [completed("external-ci-result", "success")],
      statuses: [{ context: gate.FORK_CYPRESS, state: "success" }],
    });
    assert.equal(r.state, "success");
  });
});

test.describe("readChangedFiles", () => {
  const prOf = (n, changed) => ({ number: n, changed_files: changed, head: { repo: { full_name: "o/r" } } });
  const githubWith = (files, { fail, fetchedCount, calls = [] } = {}) => ({
    rest: {
      pulls: {
        listFiles: "listFiles",
        get: async (params) => {
          calls.push("get");
          assert.equal(params.pull_number, 7);
          return { data: { number: 7, changed_files: fetchedCount } };
        },
      },
    },
    paginate: async (fn, params) => {
      assert.equal(fn, "listFiles");
      assert.equal(params.pull_number, 7);
      if (fail) throw new Error("boom");
      return files;
    },
  });
  const core = { info: () => {}, warning: () => {} };

  test("reports a docs-only internal PR", async () => {
    const github = githubWith([{ filename: "docs/a.md" }]);
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) })).docsOnly, true);
  });

  test("reports not docs-only when the file listing fails", async () => {
    const github = githubWith([], { fail: true });
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) })).docsOnly, false);
  });

  test("reports not docs-only when the listing disagrees with the PR's file count", async () => {
    const github = githubWith([{ filename: "docs/a.md" }]);
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 3) })).docsOnly, false);
  });

  test("does not call pulls.get when the PR object already carries its file count", async () => {
    const calls = [];
    const github = githubWith([{ filename: "docs/a.md" }], { calls });
    await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) });
    assert.deepEqual(calls, []);
  });

  test("fetches the file count through pulls.get when the PR object lacks it", async () => {
    const calls = [];
    const github = githubWith([{ filename: "docs/a.md" }], { fetchedCount: 1, calls });
    const pr = { number: 7, head: { repo: { full_name: "o/r" } } };
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr })).docsOnly, true);
    assert.deepEqual(calls, ["get"]);
  });

  test("reports not docs-only when the fetched file count disagrees with the listing", async () => {
    const github = githubWith([{ filename: "docs/a.md" }], { fetchedCount: 2 });
    const pr = { number: 7, head: { repo: { full_name: "o/r" } } };
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr })).docsOnly, false);
  });

  test("reports not docs-only when pulls.get fails", async () => {
    const github = githubWith([{ filename: "docs/a.md" }]);
    github.rest.pulls.get = async () => {
      throw new Error("boom");
    };
    const pr = { number: 7, head: { repo: { full_name: "o/r" } } };
    assert.equal((await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr })).docsOnly, false);
  });

  test("requires helm-ce-parity for a Helm chart change", async () => {
    const github = githubWith([{ filename: "deploy/helm/values.yaml" }]);
    const r = await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) });
    assert.deepEqual(r, { docsOnly: false, helmParity: "required" });
  });

  test("reports no Helm chart change for a docs-only PR", async () => {
    const github = githubWith([{ filename: "docs/a.md" }]);
    const r = await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) });
    assert.deepEqual(r, { docsOnly: true, helmParity: "none" });
  });

  test("counts helm-ce-parity only if it ran when the listing fails", async () => {
    const github = githubWith([], { fail: true });
    const r = await gate.readChangedFiles({ github, core, owner: "o", repo: "r", pr: prOf(7, 1) });
    assert.deepEqual(r, { docsOnly: false, helmParity: "if-run" });
  });
});

test.describe("helmParityRule", () => {
  const many = (n, extra) => {
    const files = Array.from({ length: n - extra.length }, (_, i) => ({ filename: `app/client/src/f${i}.ts` }));
    return [...files, ...extra];
  };

  test("a file under deploy/helm is required", () => {
    const files = [{ filename: "app/client/src/x.ts" }, { filename: "deploy/helm/templates/configMap.yaml" }];
    assert.equal(gate.helmParityRule({ files, expectedCount: 2 }), "required");
  });

  test("a rename out of deploy/helm is required", () => {
    const files = [{ filename: "deploy/old-chart/values.yaml", previous_filename: "deploy/helm/values.yaml" }];
    assert.equal(gate.helmParityRule({ files, expectedCount: 1 }), "required");
  });

  test("files outside deploy/helm need nothing", () => {
    const files = [{ filename: "deploy/docker/Dockerfile" }, { filename: "deploy/helmfile.yaml" }];
    assert.equal(gate.helmParityRule({ files, expectedCount: 2 }), "none");
  });

  test("an incomplete listing counts the check only if it ran", () => {
    const files = [{ filename: "app/client/src/x.ts" }];
    assert.equal(gate.helmParityRule({ files, expectedCount: 2 }), "if-run");
  });

  test("an empty listing counts the check only if it ran", () => {
    assert.equal(gate.helmParityRule({ files: [], expectedCount: 0 }), "if-run");
  });

  test("a chart change in a fully read 2,999-file listing is required", () => {
    const files = many(gate.MAX_LISTED_FILES - 1, [{ filename: "deploy/helm/Chart.yaml" }]);
    assert.equal(gate.helmParityRule({ files, expectedCount: files.length }), "required");
  });

  test("a chart change in a listing at the API cap counts the check only if it ran", () => {
    const files = many(gate.MAX_LISTED_FILES, [{ filename: "deploy/helm/Chart.yaml" }]);
    assert.equal(gate.helmParityRule({ files, expectedCount: 3500 }), "if-run");
  });

  test("a large PR without a chart change needs nothing", () => {
    const files = many(305, []);
    assert.equal(gate.helmParityRule({ files, expectedCount: files.length }), "none");
  });
});

test.describe("decide: Helm chart parity", () => {
  const HELM = "helm-ce-parity";

  test("waits on helm-ce-parity when it has not run", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "required",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success")],
    });
    assert.equal(r.state, "pending");
    assert.match(r.description, /helm-ce-parity/);
  });

  test("passes when Quality checks, Cypress and helm-ce-parity are green", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "required",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "success")],
    });
    assert.equal(r.state, "success");
    assert.equal(r.description, "Quality checks + Cypress passed; Helm chart matches CE");
  });

  test("fails on a red helm-ce-parity", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "required",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "failure")],
    });
    assert.equal(r.state, "failure");
    assert.match(r.description, /helm-ce-parity/);
  });

  test("a skipped helm-ce-parity keeps the gate pending", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "required",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "skipped")],
    });
    assert.equal(r.state, "pending");
  });

  test("a helm-ce-parity rerun that is forced pending keeps the gate pending", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "required",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "success")],
      pendingChecks: new Set([HELM]),
    });
    assert.equal(r.state, "pending");
  });

  test("helm-ce-parity is ignored when the PR does not need it", () => {
    const r = gate.decide({
      fork: false,
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "failure")],
    });
    assert.equal(r.state, "success");
  });

  test("if-run does not wait when helm-ce-parity never ran", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "if-run",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success")],
    });
    assert.equal(r.state, "success");
    assert.equal(r.description, "Quality checks + Cypress passed");
  });

  test("if-run counts a red helm-ce-parity that ran", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "if-run",
      checkRuns: [completed(QC, "success"), completed(CYPRESS, "success"), completed(HELM, "failure")],
    });
    assert.equal(r.state, "failure");
  });

  test("if-run waits on a helm-ce-parity that is still running", () => {
    const r = gate.decide({
      fork: false,
      helmParity: "if-run",
      checkRuns: [
        completed(QC, "success"),
        completed(CYPRESS, "success"),
        { name: HELM, status: "in_progress", started_at: "2026-01-01T00:00:00Z" },
      ],
    });
    assert.equal(r.state, "pending");
  });

  test("the Helm chart workflow maps to helm-ce-parity", () => {
    assert.equal(gate.WORKFLOW_TO_CHECK["Helm chart matches CE"], HELM);
  });
});

test.describe("evaluate: Helm chart parity by repository", () => {
  const sha = "abc123";
  const prOf = () => ({
    number: 7,
    state: "open",
    changed_files: 1,
    base: { ref: "release" },
    head: { sha, repo: { full_name: "appsmithorg/REPO" } },
  });
  const run = (repo, files) => {
    const written = [];
    const pr = prOf();
    pr.changed_files = files.length;
    pr.head.repo.full_name = `appsmithorg/${repo}`;
    const github = {
      rest: {
        pulls: { listFiles: "listFiles", get: async () => ({ data: pr }) },
        checks: { listForRef: "listForRef" },
        repos: {
          listCommitStatusesForRef: "listCommitStatusesForRef",
          createCommitStatus: async (params) => written.push(params),
        },
      },
      paginate: async (fn) => {
        if (fn === "listFiles") return files;
        if (fn === "listForRef") return [completed(QC, "success"), completed(CYPRESS, "success")];
        return [];
      },
    };
    const core = { info: () => {}, warning: () => {} };
    return gate
      .evaluate({ github, core, owner: "appsmithorg", repo, sha, pr, runUrl: "u" })
      .then((state) => ({ state, written }));
  };

  test("appsmith-ee requires helm-ce-parity for a chart change", async () => {
    const { state, written } = await run("appsmith-ee", [{ filename: "deploy/helm/Chart.yaml" }]);
    assert.equal(state, "pending");
    assert.match(written[0].description, /helm-ce-parity/);
  });

  test("appsmith-ee does not require helm-ce-parity for other changes", async () => {
    const { state } = await run("appsmith-ee", [{ filename: "app/client/src/x.ts" }]);
    assert.equal(state, "success");
  });

  test("appsmith-ee waits on helm-ce-parity for a chart change in a 300-file PR", async () => {
    const files = Array.from({ length: 299 }, (_, i) => ({ filename: `app/client/src/f${i}.ts` }));
    files.push({ filename: "deploy/helm/Chart.yaml" });
    const { state, written } = await run("appsmith-ee", files);
    assert.equal(state, "pending");
    assert.match(written[0].description, /helm-ce-parity/);
  });

  test("appsmith does not require helm-ce-parity for a chart change", async () => {
    const { state } = await run("appsmith", [{ filename: "deploy/helm/Chart.yaml" }]);
    assert.equal(state, "success");
  });
});

test.describe("forkCypressVerdict", () => {
  const run = (overrides) => ({
    limited: "skipped",
    full: "skipped",
    existing: "skipped",
    tags: gate.FULL_SUITE_TAG,
    spec: "",
    ...overrides,
  });

  test("a green full @tag.All run satisfies the gate", () => {
    assert.equal(gate.forkCypressVerdict(run({ full: "success" })).state, "success");
  });

  test("a green limited run leaves the gate pending", () => {
    const v = gate.forkCypressVerdict(run({ limited: "success", tags: "" }));
    assert.deepEqual(v, {
      state: "pending",
      description: "Partial Cypress run passed; the full @tag.All suite is required",
    });
  });

  test("a green run on an earlier image leaves the gate pending", () => {
    assert.equal(gate.forkCypressVerdict(run({ existing: "success", tags: "" })).state, "pending");
  });

  test("a green tag-narrowed run leaves the gate pending", () => {
    const v = gate.forkCypressVerdict(run({ full: "success", tags: "@tag.Sanity" }));
    assert.equal(v.state, "pending");
  });

  test("a green spec-scoped run leaves the gate pending", () => {
    const v = gate.forkCypressVerdict(run({ full: "success", spec: "cypress/e2e/a.ts" }));
    assert.equal(v.state, "pending");
  });

  test("a red full run fails", () => {
    assert.equal(gate.forkCypressVerdict(run({ full: "failure" })).state, "failure");
  });

  test("a red limited run fails", () => {
    assert.equal(gate.forkCypressVerdict(run({ limited: "failure", tags: "" })).state, "failure");
  });

  test("no result job ran fails closed", () => {
    assert.equal(gate.forkCypressVerdict(run({})).state, "failure");
  });

  test("more than one result job ran fails closed", () => {
    const v = gate.forkCypressVerdict(run({ limited: "success", full: "success" }));
    assert.equal(v.state, "failure");
  });
});

test.describe("publishForkCypress", () => {
  const fakeGithub = () => {
    const written = [];
    return {
      written,
      rest: { repos: { createCommitStatus: async (s) => written.push(s) } },
    };
  };

  test("writes pending, not success, for a green limited run", async () => {
    const github = fakeGithub();
    const state = await gate.publishForkCypress({
      github,
      owner: "o",
      repo: "r",
      sha: "abc",
      run: { limited: "success", full: "skipped", existing: "skipped", tags: "", spec: "" },
      runUrl: "u",
    });
    assert.equal(state, "pending");
    assert.equal(github.written.length, 1);
    assert.equal(github.written[0].context, gate.FORK_CYPRESS);
    assert.equal(github.written[0].state, "pending");
  });

  test("writes success for a green full @tag.All run", async () => {
    const github = fakeGithub();
    const state = await gate.publishForkCypress({
      github,
      owner: "o",
      repo: "r",
      sha: "abc",
      run: { limited: "skipped", full: "success", existing: "skipped", tags: "@tag.All", spec: "" },
      runUrl: "u",
    });
    assert.equal(state, "success");
    assert.equal(github.written[0].description, "Full Cypress suite (@tag.All) passed");
  });

  test("a success under the legacy ci/fork-cypress context does not pass the fork gate", () => {
    const r = gate.decide({
      fork: true,
      checkRuns: [completed("external-ci-result", "success")],
      statuses: [{ context: "ci/fork-cypress", state: "success" }],
    });
    assert.deepEqual(r, { state: "pending", description: "Waiting: approved Cypress" });
  });

  test("a pending fork-cypress result keeps the fork gate pending", () => {
    const r = gate.decide({
      fork: true,
      checkRuns: [completed("external-ci-result", "success")],
      statuses: [],
      forkCypressState: "pending",
    });
    assert.deepEqual(r, { state: "pending", description: "Waiting: approved Cypress" });
  });
});
