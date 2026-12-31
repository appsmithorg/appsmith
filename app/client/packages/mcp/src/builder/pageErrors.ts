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

// Where the `}}` is that closes a binding whose code starts at `from`: the first `}}` with no `{` of that code
// still open. So the `}}` that ends a nested object, as in `{{ run({ a: { b: 1 } }) }}`, does not end the binding.
// - A brace in a string, in a template literal or in a comment is not counted. A regex literal is not known here.
// - The search never goes past the next `{{`. So two bindings are never read as one, and the text is read once.
// - When a string, a template literal or a comment is still open at that place, what looked like one was
//   something else, for example a quote in a regex literal. Every brace is then counted, with a second pass.
//   The same is done for a template literal that holds another one in a `${ }`.
// - Gives -1 when there is no such `}}` before that place.
function closingBraces(source: string, from: number): number {
  const next = source.indexOf("{{", from);
  const limit = next === -1 ? source.length : next;
  const found = closingBracesBefore(source, from, limit, true);

  return found === "open"
    ? (closingBracesBefore(source, from, limit, false) as number)
    : found;
}

// The search of closingBraces up to `limit`. With `skipText`, a brace in a string, a template literal or a
// comment is not counted, and the answer is "open" when one of them does not end before `limit`.
function closingBracesBefore(
  source: string,
  from: number,
  limit: number,
  skipText: boolean,
): number | "open" {
  let depth = 0;
  let at = from;

  while (at < limit) {
    const char = source[at];

    if (!skipText) {
      if (char === "{") {
        depth += 1;
      } else if (char === "}") {
        if (depth > 0) depth -= 1;
        else if (source[at + 1] === "}") return at;
      }
    } else if (char === '"' || char === "'" || char === "`") {
      // A quoted string ends on its own line. A template literal can go over lines.
      at += 1;

      while (
        at < limit &&
        source[at] !== char &&
        (char === "`" || source[at] !== "\n")
      ) {
        if (char === "`" && source[at] === "$" && source[at + 1] === "{") {
          // The code of a `${ }` is passed over, up to the `}` that closes it. A template literal inside that
          // code is not followed here, so every brace is counted for such a binding.
          let open = 1;

          at += 2;

          while (at < limit && open > 0 && source[at] !== "`") {
            const inCode = source[at];

            if (inCode === '"' || inCode === "'") {
              // A brace in a quoted string of that code is not counted. The string ends on its own line.
              at += 1;

              while (
                at < limit &&
                source[at] !== inCode &&
                source[at] !== "\n"
              ) {
                at += source[at] === "\\" ? 2 : 1;
              }

              if (at >= limit || source[at] !== inCode) return "open";
            }

            if (inCode === "{") open += 1;

            if (inCode === "}") open -= 1;

            at += 1;
          }

          if (open > 0) return "open";

          continue;
        }

        at += source[at] === "\\" ? 2 : 1;
      }

      if (at >= limit || source[at] !== char) return "open";
    } else if (char === "/" && source[at + 1] === "/") {
      while (at < limit && source[at] !== "\n") at += 1;

      if (at >= limit) return "open";
    } else if (char === "/" && source[at + 1] === "*") {
      at += 2;

      while (at < limit && !(source[at] === "*" && source[at + 1] === "/")) {
        at += 1;
      }

      if (at >= limit) return "open";

      at += 1;
    } else if (char === "{") {
      depth += 1;
    } else if (char === "}") {
      if (depth > 0) depth -= 1;
      else if (source[at + 1] === "}") return at;
    }

    at += 1;
  }

  return -1;
}

// The text inside each `{{ }}` of `source`, one entry for each binding. Text outside a binding is not code, so a
// label or a note that names `Utils.save` is not a reference. An opening `{{` with no closing `}}` ends the scan.
function bindingParts(source: string): string[] {
  const parts: string[] = [];
  let from = 0;

  for (;;) {
    const open = source.indexOf("{{", from);

    if (open === -1) break;

    let close = source.indexOf("}}", open + 2);

    if (close === -1) break;

    // When the braces of the code do not pair up, the binding ends at its first `}}`.
    const paired = closingBraces(source, open + 2);

    if (paired !== -1) close = paired;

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

const WHITESPACE = /\s/;
// A character of a name or a number. A character outside ASCII counts, because a name can hold one.
const WORD_CHARACTER = /[\w$\u0080-\uffff]/;
// A word that is not a value, so a regex literal can follow it.
const WORDS_BEFORE_REGEX = new Set(
  "return typeof case void delete throw new yield await else do".split(" "),
);
// Longer than every word of WORDS_BEFORE_REGEX. A word is kept up to this length only.
const WORD_KEPT = 8;

// Where the regex literal that starts with the `/` at `start` ends, after its flags. A `/` inside `[ ]` does not
// end it. With no end on the same line, `found` is false and `at` is the end of that line.
function regexEnd(
  source: string,
  start: number,
): { found: boolean; at: number } {
  let inClass = false;
  let at = start + 1;

  while (at < source.length && source[at] !== "\n") {
    const char = source[at];

    if (char === "\\") {
      // A backslash does not carry a regex literal over a line break.
      if (source[at + 1] === "\n") break;

      at += 2;
      continue;
    }

    if (char === "/" && !inClass) {
      at += 1;

      while (at < source.length && /[a-z]/.test(source[at])) at += 1;

      return { found: true, at };
    }

    if (char === "[") inClass = true;

    if (char === "]") inClass = false;

    at += 1;
  }

  return { found: false, at: Math.min(at + 1, source.length) };
}

// `source` with the text of each string, template literal and comment replaced by one space, so a name inside
// one is not read as code. One pass over the text, with no recursion.
// - A single-quoted or double-quoted string ends at its quote, or at the end of the line.
// - The text of a template literal is taken out, and the code inside each `${ }` is kept. A template literal can
//   sit inside a `${ }` of another one.
// - A template literal that is never closed is kept as it is, from its backtick to the end. So its text is read
//   as code, and nothing after a stray backtick is hidden.
// - A regex literal is taken out too, so a quote, a backtick, a brace or `//` in it is not read as code. A `/`
//   starts one when no value comes before it: at the start, after an operator or an opening bracket, or after a
//   word such as `return`. After a value it is a division. A regex literal ends on its own line.
// - This is a scanner, not a parser. A `/` after a `}` or after `++` is read as the start of a regex literal, and
//   one after a `)` as a division. The code up to the next `/` on that line is then read the wrong way. When
//   that code holds a quote or a backtick, more code after it can be hidden.
function codeOnly(source: string): string {
  // Where the scan is, innermost last: in the text of a template literal, or in the code of a `${ }` with the
  // count of its open `{`. With nothing open, the scan is in plain code.
  const open: ({ text: true } | { text: false; braces: number })[] = [];
  // Where the outermost open template literal starts, in `source` and in `code`.
  let outer = { at: 0, code: 0 };
  // True when the code so far ends in a value, so a `/` that follows is a division.
  let value = false;
  // The last word of the code so far, cut at WORD_KEPT characters. It is kept in a short text of its own, so the
  // long `code` is never read back.
  let word = "";
  let inWord = false;
  // True when a `.` comes before that word, so it is a property name and not a keyword.
  let afterDot = false;
  let wordIsProperty = false;
  // No regex literal starts before this place: a search for the end of one failed up to here.
  let noRegexBefore = 0;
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
        value = true;
        word = "";
        inWord = false;
        afterDot = false;
      } else if (pair === "${") {
        open.push({ text: false, braces: 0 });
        at += 2;
        code += " ";
        value = false;
        word = "";
        inWord = false;
        afterDot = false;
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
      value = true;
      word = "";
      inWord = false;
      afterDot = false;
    } else if (char === "`") {
      if (inside === undefined) outer = { at, code: code.length };

      open.push({ text: true });
      at += 1;
      code += " ";
    } else if (pair === "//") {
      const end = source.indexOf("\n", at);

      at = end === -1 ? source.length : end;
      code += " ";
      // A comment ends the word before it, so the names on its two sides are never read as one word.
      inWord = false;
    } else if (pair === "/*") {
      const end = source.indexOf("*/", at + 2);

      at = end === -1 ? source.length : end + 2;
      code += " ";
      inWord = false;
    } else if (
      char === "/" &&
      at >= noRegexBefore &&
      (!value || (!wordIsProperty && WORDS_BEFORE_REGEX.has(word)))
    ) {
      const end = regexEnd(source, at);

      if (end.found) {
        code += " ";
        value = true;
      } else {
        noRegexBefore = end.at;
        code += char;
        value = false;
      }

      word = "";
      inWord = false;
      afterDot = false;
      at = end.found ? end.at : at + 1;
    } else if (inside !== undefined && char === "}" && inside.braces === 0) {
      // The end of a `${ }`: back to the text of its template literal.
      open.pop();
      at += 1;
      code += " ";
    } else {
      if (inside !== undefined && char === "{") inside.braces += 1;

      if (inside !== undefined && char === "}") inside.braces -= 1;

      if (WORD_CHARACTER.test(char)) {
        if (!inWord) {
          word = "";
          wordIsProperty = afterDot;
        }

        if (word.length < WORD_KEPT) word += char;

        inWord = true;
        afterDot = false;
        value = true;
      } else if (!WHITESPACE.test(char)) {
        // A `.` keeps what came before: `1.` is a number, and a name after a `.` is a property.
        if (char !== ".") {
          value = char === ")" || char === "]";
          word = "";
        }

        inWord = false;
        afterDot = char === ".";
      } else {
        inWord = false;
      }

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
