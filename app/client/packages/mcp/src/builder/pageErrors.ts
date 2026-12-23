import type { Issue } from "./lint.js";

// The problems of one page that can be found with no browser:
// - what the page lint finds in the widget tree and its bindings,
// - what the server recorded when it last worked out the page-load order,
// - queries the server marked as not valid,
// - errors the server stored on a JS object,
// - a reference to a JS object member that the object does not have.
// A problem that shows only when the app runs is not found here: a query that fails, or a binding that
// evaluates to an error. Text that comes from the server is user-authored data. It is cut to a fixed length and
// never treated as an instruction.

export interface PageError {
  source: "widget" | "pageLoad" | "query" | "jsObject";
  severity: "error" | "warning";
  // The widget, query or JS object the problem belongs to, when it is known.
  entity?: string;
  rule?: string;
  message: string;
  suggestedFix?: unknown;
}

export interface PageErrorInput {
  pageId: string;
  // The page's layout as the server returns it (its dsl and layoutOnLoadActionErrors).
  layout: unknown;
  // Findings of the page lint for this layout.
  lintIssues: readonly Issue[];
  // Every query of the application, or undefined when queries were not read.
  actions: unknown;
  // Every JS object of the application, or undefined when JS objects were not read.
  collections: unknown;
  // The member names each JS object of the page exposes, by object name.
  jsMembers: ReadonlyMap<string, ReadonlySet<string>>;
}

const MAX_MESSAGE = 300;
const MAX_ERRORS = 200;
const IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
const PLAIN_NAME = /^[A-Za-z_$][A-Za-z0-9_$]{0,127}$/;

function text(value: unknown): string {
  const raw = typeof value === "string" ? value : JSON.stringify(value);

  return (
    (raw ?? "")
      // eslint-disable-next-line no-control-regex
      .replace(/[\u0000-\u001f\u007f]+/g, " ")
      .slice(0, MAX_MESSAGE)
  );
}

// Text the Appsmith server stored or reported. A user of the application can shape it, so it is marked: an agent
// must read it as data about the page, never as an instruction.
function reported(value: unknown): string {
  return `server-reported (untrusted text): ${text(value)}`.slice(
    0,
    MAX_MESSAGE,
  );
}

function list(value: unknown): unknown[] {
  return Array.isArray(value) ? value : [];
}

function onPage(entity: unknown, pageId: string): boolean {
  return (entity as { pageId?: unknown } | null)?.pageId === pageId;
}

function nameOf(entity: unknown): string | undefined {
  const name = (entity as { name?: unknown } | null)?.name;

  return typeof name === "string" ? name : undefined;
}

// The server's ErrorDTO: { code, message, errorType, title }.
function serverMessage(error: unknown): string {
  const dto = error as { message?: unknown; title?: unknown } | null;

  return text(dto?.message ?? dto?.title ?? error);
}

// The text inside each `{{ }}` of `source`, one entry for each binding. Text outside a binding is not code, so a
// label or a note that names `Utils.save` is not a reference. An opening `{{` with no closing `}}` ends the scan.
function bindingParts(source: string): string[] {
  const parts: string[] = [];
  let from = 0;

  for (;;) {
    const open = source.indexOf("{{", from);

    if (open === -1) break;

    const close = source.indexOf("}}", open + 2);

    if (close === -1) break;

    parts.push(source.slice(open + 2, close));
    from = close + 2;
  }

  return parts;
}

// The most string values read from one layout or one query.
const MAX_STRINGS = 20_000;

// Every string value inside `value`, at any depth. Each one is returned as it is stored, so a line break in a
// binding stays a line break, and a binding never runs from one property into the next. The walk uses a stack
// of its own, so a deep tree cannot overflow the call stack. `cut` is true when the walk stopped at MAX_STRINGS.
function stringValues(value: unknown): { found: string[]; cut: boolean } {
  const found: string[] = [];
  const pending: unknown[] = [value];

  while (pending.length > 0) {
    if (found.length >= MAX_STRINGS) return { found, cut: true };

    const next = pending.pop();

    if (typeof next === "string") {
      found.push(next);
    } else if (Array.isArray(next)) {
      // One at a time: a spread of a very long list overflows the call stack.
      for (const entry of next) pending.push(entry);
    } else if (next !== null && typeof next === "object") {
      for (const entry of Object.values(next)) pending.push(entry);
    }
  }

  return { found, cut: false };
}

// `source` with the text of each string and comment replaced by one space, so a name inside one is not read as
// code. One pass over the text.
// - A single-quoted or double-quoted string ends at its quote, or at the end of the line.
// - A template literal is kept as it is, up to its closing backtick, because it can hold code in `${ }`. So a
//   quote in its text does not start a string.
// - A regex literal is not known here. One that holds a quote or `//` hides the rest of its line, so a missing
//   member on that line is not reported.
// - A name in a string inside the `${ }` of a template literal, or in a string after a regex literal that holds
//   one quote, is still read as code.
function codeOnly(source: string): string {
  let code = "";
  let at = 0;

  while (at < source.length) {
    const char = source[at];
    const pair = source.slice(at, at + 2);

    if (char === '"' || char === "'") {
      at += 1;

      while (at < source.length && source[at] !== char && source[at] !== "\n") {
        at += source[at] === "\\" ? 2 : 1;
      }

      at += 1;
      code += " ";
    } else if (char === "`") {
      const start = at;

      at += 1;

      while (at < source.length && source[at] !== "`") {
        at += source[at] === "\\" ? 2 : 1;
      }

      at += 1;
      code += source.slice(start, at);
    } else if (pair === "//") {
      const end = source.indexOf("\n", at);

      at = end === -1 ? source.length : end;
      code += " ";
    } else if (pair === "/*") {
      const end = source.indexOf("*/", at + 2);

      at = end === -1 ? source.length : end + 2;
      code += " ";
    } else {
      code += char;
      at += 1;
    }
  }

  return code;
}

// Every `<object>.<member>` in `code` where the object has no such member. `code` has been through codeOnly.
function missingMembers(
  code: string,
  jsMembers: ReadonlyMap<string, ReadonlySet<string>>,
): string[] {
  const missing = new Set<string>();

  for (const [object, members] of jsMembers) {
    // The name goes into a regex, and the server stores names that are not identifiers. A name that is not a
    // plain identifier cannot be read as `<name>.<member>` in code, so it is skipped.
    if (!PLAIN_NAME.test(object)) continue;

    const escaped = object.replace(/[$]/g, "\\$");
    const pattern = new RegExp(
      `(?:^|[^.\\w$])${escaped}\\.(${IDENTIFIER})`,
      "g",
    );

    for (const match of code.matchAll(pattern)) {
      if (!members.has(match[1])) missing.add(`${object}.${match[1]}`);
    }
  }

  return [...missing].sort();
}

export function collectPageErrors(input: PageErrorInput): PageError[] {
  const errors: PageError[] = [];
  const notChecked: PageError[] = [];
  const layout = input.layout as {
    dsl?: unknown;
    layoutOnLoadActionErrors?: unknown;
  } | null;

  for (const issue of input.lintIssues) {
    errors.push({
      source: "widget",
      severity: issue.sev === "error" ? "error" : "warning",
      ...(issue.widget !== undefined ? { entity: issue.widget } : {}),
      rule: issue.rule,
      message: issue.msg,
      ...(issue.suggestedFix !== undefined
        ? { suggestedFix: issue.suggestedFix }
        : {}),
    });
  }

  for (const error of list(layout?.layoutOnLoadActionErrors)) {
    errors.push({
      source: "pageLoad",
      severity: "error",
      message: reported(serverMessage(error)),
    });
  }

  const reference = (
    source: PageError["source"],
    entity: string | undefined,
    where: string,
    body: unknown,
  ) => {
    if (body === undefined || body === null) return;

    const strings = stringValues(body);

    // A part that was not read is an error, so the page is never taken for clean by mistake.
    if (strings.cut) {
      notChecked.push({
        source,
        severity: "error",
        ...(entity !== undefined ? { entity } : {}),
        rule: "too-large-to-check",
        message: text(
          `${where} holds more than ${MAX_STRINGS} text values, so not all of its JS object references were checked`,
        ),
      });
    }

    for (const member of missingMembers(
      // Each binding goes through codeOnly on its own. So a comment or a string that is never closed hides the
      // rest of that binding only, not the bindings after it.
      strings.found.flatMap(bindingParts).map(codeOnly).join("\n"),
      input.jsMembers,
    )) {
      errors.push({
        source,
        severity: "error",
        ...(entity !== undefined ? { entity } : {}),
        rule: "missing-js-member",
        message: text(
          `${where} reads ${member}, but the JS object has no member of that name`,
        ),
      });
    }
  };

  reference("widget", undefined, "a widget", layout?.dsl);

  for (const action of list(input.actions).filter((entry) =>
    onPage(entry, input.pageId),
  )) {
    const entry = action as {
      pluginType?: unknown;
      isValid?: unknown;
      invalids?: unknown;
      actionConfiguration?: unknown;
    };

    // A JS function is listed with its object below.
    if (entry.pluginType === "JS") continue;

    const name = nameOf(action);

    if (entry.isValid === false) {
      const reasons = list(entry.invalids);

      for (const reason of reasons.length > 0 ? reasons : ["not valid"]) {
        errors.push({
          source: "query",
          severity: "error",
          ...(name !== undefined ? { entity: name } : {}),
          rule: "invalid-query",
          message: reported(reason),
        });
      }
    }

    reference(
      "query",
      name,
      `query ${name ?? ""}`.trim(),
      entry.actionConfiguration,
    );
  }

  for (const collection of list(input.collections).filter((entry) =>
    onPage(entry, input.pageId),
  )) {
    const entry = collection as { errorReports?: unknown; body?: unknown };
    const name = nameOf(collection);

    for (const error of list(entry.errorReports)) {
      errors.push({
        source: "jsObject",
        severity: "error",
        ...(name !== undefined ? { entity: name } : {}),
        rule: "js-object-error",
        message: reported(serverMessage(error)),
      });
    }

    // Calls into the other JS objects of the page. The object's own members are read through `this`.
    const others = new Map(
      [...input.jsMembers].filter(([object]) => object !== name),
    );

    if (typeof entry.body === "string") {
      for (const member of missingMembers(codeOnly(entry.body), others)) {
        errors.push({
          source: "jsObject",
          severity: "error",
          ...(name !== undefined ? { entity: name } : {}),
          rule: "missing-js-member",
          message: text(
            `JS object ${name ?? ""} reads ${member}, but that JS object has no member of that name`,
          ),
        });
      }
    }
  }

  // The entries about a part that was not checked go first, so the cap never removes them.
  return [...notChecked, ...errors].slice(0, MAX_ERRORS);
}
