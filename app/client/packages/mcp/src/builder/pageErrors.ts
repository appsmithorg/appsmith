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
// A read of `<name>.<member>` that is not itself a property of something else.
const MEMBER_READ = new RegExp(
  `(?:^|[^.\\w$])(${IDENTIFIER})\\.(${IDENTIFIER})`,
  "g",
);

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

// The limits of one page check, over the layout, every query and every JS object together:
// - the values the walk may take up, of any type;
// - the characters of text it may read as code. Text with no `{{` holds no binding and is not counted, so an
//   embedded image or a long static list does not use the limit up.
// A page of a real application stays far below both. They bound the work for stored data of any size.
const MAX_VALUES = 500_000;
const MAX_TEXT = 5_000_000;

// What is left of the two limits. One budget is shared by all parts of one page check.
interface Budget {
  values: number;
  text: number;
}

// Every string value inside `value`, at any depth. Each one is returned as it is stored, so a line break in a
// binding stays a line break, and a binding never runs from one property into the next. The walk uses a stack
// of its own, so a deep tree cannot overflow the call stack.
//
// `cut` says why the walk stopped early:
// - "part": this value holds more than MAX_STRINGS strings;
// - "page": the budget of the page check ran out. The stack never holds more values than the budget allows.
function stringValues(
  value: unknown,
  budget: Budget,
): { found: string[]; cut?: "part" | "page" } {
  const found: string[] = [];
  const pending: unknown[] = [value];

  while (pending.length > 0) {
    if (found.length >= MAX_STRINGS) return { found, cut: "part" };

    const next = pending.pop();

    if (typeof next === "string") {
      // Text with no binding is never read as code. It still counts as one of the strings of this part.
      const size = next.includes("{{") ? next.length : 0;

      if (size > budget.text) return { found, cut: "page" };

      budget.text -= size;
      found.push(next);
    } else if (next !== null && typeof next === "object") {
      // One at a time: a spread of a very long list overflows the call stack.
      for (const entry of Array.isArray(next) ? next : Object.values(next)) {
        if (budget.values <= 0) return { found, cut: "page" };

        budget.values -= 1;
        pending.push(entry);
      }
    }
  }

  return { found };
}

// `source` with the text of each string, template literal and comment replaced by one space, so a name inside
// one is not read as code. One pass over the text, with no recursion.
// - A single-quoted or double-quoted string ends at its quote, or at the end of the line.
// - The text of a template literal is taken out, and the code inside each `${ }` is kept. A template literal can
//   sit inside a `${ }` of another one.
// - A template literal that is never closed is kept as it is, from its backtick to the end. So its text is read
//   as code, and nothing after a stray backtick is hidden.
// - A regex literal is not known here. One that holds a quote or `//` hides the rest of its line, and one that
//   holds a brace inside a `${ }` moves the end of that `${ }`. A missing member there may not be reported.
function codeOnly(source: string): string {
  // Where the scan is, innermost last: in the text of a template literal, or in the code of a `${ }` with the
  // count of its open `{`. With nothing open, the scan is in plain code.
  const open: ({ text: true } | { text: false; braces: number })[] = [];
  // Where the outermost open template literal starts, in `source` and in `code`.
  let outer = { at: 0, code: 0 };
  let code = "";
  let at = 0;

  while (at < source.length) {
    const char = source[at];
    const pair = source.slice(at, at + 2);
    const inside = open[open.length - 1];

    if (inside?.text) {
      if (char === "`") {
        open.pop();
        at += 1;
      } else if (pair === "${") {
        open.push({ text: false, braces: 0 });
        at += 2;
        code += " ";
      } else {
        at += char === "\\" ? 2 : 1;
      }
    } else if (char === '"' || char === "'") {
      at += 1;

      while (at < source.length && source[at] !== char && source[at] !== "\n") {
        at += source[at] === "\\" ? 2 : 1;
      }

      at += 1;
      code += " ";
    } else if (char === "`") {
      if (inside === undefined) outer = { at, code: code.length };

      open.push({ text: true });
      at += 1;
      code += " ";
    } else if (pair === "//") {
      const end = source.indexOf("\n", at);

      at = end === -1 ? source.length : end;
      code += " ";
    } else if (pair === "/*") {
      const end = source.indexOf("*/", at + 2);

      at = end === -1 ? source.length : end + 2;
      code += " ";
    } else if (inside !== undefined && char === "}" && inside.braces === 0) {
      // The end of a `${ }`: back to the text of its template literal.
      open.pop();
      at += 1;
      code += " ";
    } else {
      if (inside !== undefined && char === "{") inside.braces += 1;

      if (inside !== undefined && char === "}") inside.braces -= 1;

      code += char;
      at += 1;
    }
  }

  return open.length === 0
    ? code
    : code.slice(0, outer.code) + source.slice(outer.at);
}

// Every `<object>.<member>` in `code` where the object has no such member. `code` has been through codeOnly.
function missingMembers(
  code: string,
  jsMembers: ReadonlyMap<string, ReadonlySet<string>>,
): string[] {
  const missing = new Set<string>();

  // One pass over the code, whatever the number of JS objects. The server stores names that are not identifiers.
  // Such a name cannot be read as `<name>.<member>` in code, and a very long one is skipped.
  for (const [, object, member] of code.matchAll(MEMBER_READ)) {
    const members = PLAIN_NAME.test(object) ? jsMembers.get(object) : undefined;

    if (members !== undefined && !members.has(member)) {
      missing.add(`${object}.${member}`);
    }
  }

  return [...missing].sort();
}

export function collectPageErrors(input: PageErrorInput): PageError[] {
  const errors: PageError[] = [];
  // The entries of `errors` that say a part of the page was not checked.
  const notChecked: PageError[] = [];
  const budget: Budget = { values: MAX_VALUES, text: MAX_TEXT };
  // True when the budget ran out. The entry that says so is written once, and no later part is read.
  let pageCut = false;
  const layout = input.layout as {
    dsl?: unknown;
    layoutOnLoadActionErrors?: unknown;
  } | null;
  // A part that was not read is an error, so the page is never taken for clean by mistake.
  const tooLarge = (
    source: PageError["source"],
    entity: string | undefined,
    message: string,
  ) => {
    const entry: PageError = {
      source,
      severity: "error",
      ...(entity !== undefined ? { entity } : {}),
      rule: "too-large-to-check",
      message: text(message),
    };

    errors.push(entry);
    notChecked.push(entry);
  };
  const pageTooLarge = (where: string) =>
    `the page is too large to check in full. From ${where} on, JS object references were not checked`;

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
    if (body === undefined || body === null || pageCut) return;

    const strings = stringValues(body, budget);

    if (strings.cut !== undefined) {
      pageCut = strings.cut === "page";
      tooLarge(
        source,
        entity,
        pageCut
          ? pageTooLarge(where)
          : `${where} holds more than ${MAX_STRINGS} text values, so not all of its JS object references were checked`,
      );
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

    if (typeof entry.body === "string" && !pageCut) {
      if (entry.body.length > budget.text) {
        pageCut = true;
        tooLarge(
          "jsObject",
          name,
          pageTooLarge(`JS object ${name ?? ""}`.trim()),
        );
        continue;
      }

      budget.text -= entry.body.length;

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

  // Below the cap, the entries stay in the order they were found.
  if (errors.length <= MAX_ERRORS) return errors;

  // Above it, the entries about a part that was not checked go first, so the cap never removes them.
  const kept = new Set(notChecked);

  return [...notChecked, ...errors.filter((entry) => !kept.has(entry))].slice(
    0,
    MAX_ERRORS,
  );
}
