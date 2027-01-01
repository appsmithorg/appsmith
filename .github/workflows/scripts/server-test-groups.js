"use strict";

// Splits the server unit test classes into groups of similar run time, for the
// parallel jobs in server-build.yml.
//
//   node server-test-groups.js plan --root app/server \
//     --durations app/server/test-durations.json --groups 7 --group 2
//     Prints the value of `-Dtest` for group 2.
//
//   node server-test-groups.js record --root app/server
//     Reads the surefire reports under app/server and prints the seconds each
//     test class took, as JSON.
//
//   node server-test-groups.js refresh --root app/server \
//     --durations app/server/test-durations.json a.json b.json ...
//     Updates the durations file from recorded files.
//
// The group of a class depends only on the durations file, the number of groups
// and the class name. It does not depend on which other classes exist, because the
// jobs of one run can check out different merge commits. If they planned from the
// list of classes, one new class could move the others and leave some unrun.
//
// The last group runs every class that no other group names, so a class that this
// script does not find still runs.

const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const TEST_METHOD = /@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/;
// Without a minimum, every class recorded as 0 s would go to the same group.
const MIN_SECONDS = 0.1;
const SKIPPED_DIRS = new Set(["node_modules", ".git"]);

function walk(dir, visit) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (!SKIPPED_DIRS.has(entry.name)) walk(full, visit);
    } else if (entry.isFile()) {
      visit(full, entry.name, full.split(path.sep).join("/"));
    }
  }
}

// A surefire execution with a fixed `<test>` runs that class with its own JVM
// setup, in every group. No group may also select it through `-Dtest`.
function pinnedTests(pomText) {
  return [...pomText.matchAll(/<test>\s*(\w+)\s*<\/test>/g)].map((m) => m[1]);
}

// Integration tests run through failsafe, not in these groups.
function isIntegrationTest(name) {
  return name.endsWith("IT");
}

// Returns the simple names of the unit test classes, and the pinned ones apart.
// Classes that share a simple name are one entry: `-Dtest` selects them together.
function discover(root) {
  const classes = new Set();
  const pinned = new Set();
  walk(root, (file, name, posixPath) => {
    if (name === "pom.xml") {
      pinnedTests(fs.readFileSync(file, "utf8")).forEach((t) => pinned.add(t));
    } else if (name.endsWith(".java") && posixPath.includes("/src/test/java/")) {
      const cls = name.slice(0, -".java".length);
      if (!isIntegrationTest(cls) && TEST_METHOD.test(fs.readFileSync(file, "utf8"))) classes.add(cls);
    }
  });
  for (const cls of pinned) classes.delete(cls);
  return { classes: [...classes].sort(), pinned: [...pinned].sort() };
}

// Longest class first, each into the group with the least total so far. A class
// without a recorded duration goes to a group by a hash of its name.
function groupPicker(durations, groupCount) {
  const totals = Array(groupCount).fill(0);
  const recorded = new Map();
  const longestFirst = Object.entries(durations).sort(
    ([a, x], [b, y]) => y - x || (a < b ? -1 : 1),
  );
  for (const [name, seconds] of longestFirst) {
    const group = totals.indexOf(Math.min(...totals));
    totals[group] += Math.max(seconds, MIN_SECONDS);
    recorded.set(name, group + 1);
  }
  const groupOf = (name) =>
    recorded.get(name) ??
    (crypto.createHash("sha256").update(name).digest().readUInt32BE(0) % groupCount) + 1;
  return { groupOf, totals };
}

// Returns the `-Dtest` value: a list of classes, or for the last group everything
// except the classes of the other groups.
function testSelection({ classes, pinned }, durations, groupCount, group) {
  const { groupOf } = groupPicker(durations, groupCount);
  if (group === groupCount) {
    const elsewhere = classes.filter((name) => groupOf(name) !== group);
    // Surefire still runs the @Nested classes of a class excluded by its name alone.
    return ["!*IT", ...[...pinned, ...elsewhere].flatMap((name) => [`!${name}`, `!${name}$*`])].join(",");
  }
  const selected = classes.filter((name) => groupOf(name) === group);
  // An empty `-Dtest` would run every test.
  if (selected.length === 0) throw new Error(`Group ${group} of ${groupCount} has no test classes`);
  return selected.join(",");
}

// Surefire writes one TEST-<class>.xml per test class. Its <testsuite> element has
// the run time, which includes nested classes.
function recordDurations(root) {
  const { pinned } = discover(root);
  const seconds = {};
  walk(root, (file, name, posixPath) => {
    if (!/^TEST-.*\.xml$/.test(name) || !posixPath.includes("/surefire-reports/")) return;
    const suite = fs.readFileSync(file, "utf8").match(/<testsuite\b[^>]*>/);
    const fqcn = suite?.[0].match(/\sname="([^"]+)"/)?.[1];
    const time = Number(suite?.[0].match(/\stime="([^"]+)"/)?.[1].replace(/,/g, ""));
    if (!fqcn || Number.isNaN(time)) return;
    const cls = fqcn.split(".").pop().split("$")[0];
    if (!pinned.includes(cls)) seconds[cls] = (seconds[cls] || 0) + time;
  });
  return seconds;
}

function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const middle = sorted.length >> 1;
  return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
}

// A class in several recorded files gets its median. A class in none of them keeps
// its current time, because a group can lack a file, for example after a rerun. A
// class that no longer exists is dropped.
function refreshDurations(current, files, classes) {
  const samples = new Map();
  for (const file of files) {
    for (const [name, seconds] of Object.entries(file)) {
      samples.set(name, [...(samples.get(name) || []), seconds]);
    }
  }
  const refreshed = {};
  for (const name of classes) {
    if (samples.has(name)) refreshed[name] = median(samples.get(name));
    else if (name in current) refreshed[name] = current[name];
  }
  return refreshed;
}

// Sorted, one class per line, so that a refresh gives a readable diff.
function formatDurations(durations) {
  const sorted = Object.keys(durations).sort();
  return JSON.stringify(
    Object.fromEntries(sorted.map((name) => [name, Number(durations[name].toFixed(1))])),
    null,
    2,
  );
}

const readJson = (file) => JSON.parse(fs.readFileSync(file, "utf8"));

function main([command, ...rest]) {
  const options = {};
  let i = 0;
  for (; rest[i]?.startsWith("--"); i += 2) options[rest[i].slice(2)] = rest[i + 1];
  const files = rest.slice(i);
  if (!options.root) throw new Error("Usage: server-test-groups.js plan|record|refresh --root <dir> ...");

  if (command === "record") {
    console.log(formatDurations(recordDurations(options.root)));
    return;
  }
  if (command === "refresh") {
    if (files.length === 0) throw new Error("refresh needs at least one recorded file");
    const { classes } = discover(options.root);
    const refreshed = refreshDurations(readJson(options.durations), files.map(readJson), classes);
    fs.writeFileSync(options.durations, formatDurations(refreshed) + "\n");
    return;
  }
  if (command !== "plan") throw new Error(`Unknown command: ${command}`);

  const groupCount = Number(options.groups);
  const group = Number(options.group);
  if (!Number.isInteger(groupCount) || !Number.isInteger(group) || group < 1 || group > groupCount) {
    throw new Error(`Invalid --group ${options.group} of --groups ${options.groups}`);
  }
  const durations = readJson(options.durations);
  const found = discover(options.root);
  const { groupOf, totals } = groupPicker(durations, groupCount);
  const mine = found.classes.filter((name) => groupOf(name) === group);
  const unrecorded = mine.filter((name) => !(name in durations));
  console.error(
    `Group ${group} of ${groupCount}: ${mine.length} of ${found.classes.length} test classes, ` +
      `${Math.round(totals[group - 1])} s recorded, ${unrecorded.length} classes without a recorded time`,
  );
  console.log(testSelection(found, durations, groupCount, group));
}

if (require.main === module) {
  try {
    main(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exit(1);
  }
}

module.exports = {
  discover,
  formatDurations,
  groupPicker,
  recordDurations,
  refreshDurations,
  testSelection,
};
