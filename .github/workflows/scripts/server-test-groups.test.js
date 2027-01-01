"use strict";

// Run with: find .github/workflows/scripts -name '*.test.js' -exec node --test {} +
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const {
  discover,
  formatDurations,
  groupPicker,
  recordDurations,
  refreshDurations,
  testSelection,
} = require("./server-test-groups.js");

const GROUPS = 7;

function tree(t, files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "server-test-groups-"));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  for (const [name, content] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(root, name)), { recursive: true });
    fs.writeFileSync(path.join(root, name), content);
  }
  return root;
}

const names = (count, prefix = "Class") => Array.from({ length: count }, (_, i) => `${prefix}${i}Test`);
const allGroups = Array.from({ length: GROUPS }, (_, i) => i + 1);

test.describe("discover", () => {
  test("finds unit test classes by their test methods, once per simple name", (t) => {
    const root = tree(t, {
      "server/src/test/java/a/FooTest.java": "@Test void x() {}",
      "server/src/test/java/b/FooTest.java": "@Test void x() {}",
      "server/src/test/java/a/ShareTestEE.java": "@ParameterizedTest void x() {}",
      "server/src/test/java/a/TestHelper.java": "class TestHelper {}",
      "server/src/test/java/a/GitIT.java": "@Test void x() {}",
      "server/src/main/java/a/Main.java": "@Test void x() {}",
    });
    assert.deepEqual(discover(root), { classes: ["FooTest", "ShareTestEE"], pinned: [] });
  });

  test("keeps classes that a pom runs in their own execution out of the list", (t) => {
    const root = tree(t, {
      "plugin/pom.xml": "<configuration><test>ProxyTest</test></configuration>",
      "plugin/src/test/java/ProxyTest.java": "@Test void x() {}",
      "plugin/src/test/java/OtherTest.java": "@Test void x() {}",
    });
    assert.deepEqual(discover(root), { classes: ["OtherTest"], pinned: ["ProxyTest"] });
  });
});

test.describe("testSelection", () => {
  const recorded = Object.fromEntries(names(60).map((name, i) => [name, 60 - i]));
  const classes = [...names(60), ...names(40, "New")];
  const select = (found, group) => testSelection({ classes: found, pinned: ["ProxyTest"] }, recorded, GROUPS, group);

  test("every class runs in exactly one group", () => {
    const included = allGroups.slice(0, -1).flatMap((group) => select(classes, group).split(","));
    assert.equal(new Set(included).size, included.length);

    const excluded = select(classes, GROUPS).split(",");
    assert.deepEqual(excluded.slice(0, 3), ["!*IT", "!ProxyTest", "!ProxyTest$*"]);
    assert.deepEqual(excluded.slice(3).sort(), included.flatMap((name) => [`!${name}`, `!${name}$*`]).sort());
    assert.ok(included.length < classes.length, "the last group has classes of its own");
  });

  test("a new class does not move any other class", () => {
    for (const group of allGroups.slice(0, -1)) {
      const before = select(classes, group).split(",");
      const after = select([...classes, "AddedTest"], group).split(",");
      assert.deepEqual(after.filter((name) => name !== "AddedTest"), before);
    }
  });

  test("a removed class does not move any other class", () => {
    const [removed, ...rest] = classes;
    for (const group of allGroups.slice(0, -1)) {
      const before = select(classes, group).split(",");
      assert.deepEqual(select(rest, group).split(","), before.filter((name) => name !== removed));
    }
  });

  test("fails for a group without classes, because an empty -Dtest runs every test", () => {
    assert.throws(() => testSelection({ classes: [], pinned: [] }, {}, GROUPS, 1), /Group 1 of 7 has no test classes/);
  });
});

test.describe("groupPicker", () => {
  test("gives the groups similar totals", () => {
    const { totals } = groupPicker(Object.fromEntries(names(200).map((name, i) => [name, (i % 20) + 1])), GROUPS);
    assert.ok(Math.max(...totals) - Math.min(...totals) <= 1, `totals: ${totals}`);
  });

  test("spreads classes recorded as 0 s and classes without a time", () => {
    for (const durations of [Object.fromEntries(names(210).map((name) => [name, 0])), {}]) {
      const { groupOf } = groupPicker(durations, GROUPS);
      const counts = allGroups.map((group) => names(210).filter((name) => groupOf(name) === group).length);
      assert.ok(Math.min(...counts) >= 15 && Math.max(...counts) <= 50, `counts: ${counts}`);
    }
  });
});

test.describe("durations", () => {
  const report = (name, time) => `<?xml version="1.0"?><testsuite xmlns:x="y" name="${name}" time="${time}" tests="1">`;

  test("reads class times from surefire reports", (t) => {
    const root = tree(t, {
      "server/target/surefire-reports/TEST-a.FooTest.xml": report("a.FooTest", "1,002.5"),
      "server/target/surefire-reports/TEST-b.FooTest.xml": report("b.FooTest", "1"),
      "server/target/surefire-reports/TEST-a.BarTest$Nested.xml": report("a.BarTest$Nested", "2"),
      "server/target/other/TEST-a.IgnoredTest.xml": report("a.IgnoredTest", "9"),
      "plugin/pom.xml": "<test>ProxyTest</test>",
      "plugin/target/surefire-reports/TEST-a.ProxyTest.xml": report("a.ProxyTest", "3"),
    });
    assert.deepEqual(recordDurations(root), { FooTest: 1003.5, BarTest: 2 });
  });

  test("refreshes by median, keeps the time of a class that no file has, and drops a removed class", () => {
    const current = { ATest: 7, BTest: 7, MissingGroupTest: 4, RemovedTest: 5 };
    const files = [{ BTest: 1, ATest: 2.04 }, { BTest: 9 }, { BTest: 3, NewTest: 6, OtherBranchTest: 8 }];
    const classes = ["ATest", "BTest", "MissingGroupTest", "NewTest", "UnrecordedTest"];
    assert.deepEqual(refreshDurations(current, files, classes), {
      ATest: 2.04,
      BTest: 3,
      MissingGroupTest: 4,
      NewTest: 6,
    });
  });

  test("prints sorted, rounded values, one class per line", () => {
    assert.equal(formatDurations({ BTest: 3, ATest: 2.04 }), '{\n  "ATest": 2,\n  "BTest": 3\n}');
  });
});
