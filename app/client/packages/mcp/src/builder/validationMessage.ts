import type { z } from "zod";

// Turns zod issues into the errors a tool returns. Two cases get more than zod's own message:
// - a union that matched no shape says "Invalid input". The issues of its members say why, so the first few are
//   added. A union with its own message (see expectedShapes in schema.ts) keeps it;
// - an unknown `type` or enum value lists every option. When the input is given, the nearest option is named
//   first, so a misspelt widget type gets "did you mean".
export interface ValidationMessage {
  path: string;
  message: string;
}

const MEMBER_REASONS_MAX = 4;
const DEFAULT_UNION_MESSAGE = "Invalid input";

function valueAt(input: unknown, path: readonly (string | number)[]): unknown {
  let current = input;

  for (const key of path) {
    if (typeof current !== "object" || current === null) return undefined;

    current = (current as Record<string | number, unknown>)[key];
  }

  return current;
}

// Edit distance between two short strings.
function distance(a: string, b: string): number {
  let previous = Array.from({ length: b.length + 1 }, (_, index) => index);

  for (let i = 1; i <= a.length; i += 1) {
    const row = [i];

    for (let j = 1; j <= b.length; j += 1) {
      row.push(
        Math.min(
          previous[j] + 1,
          row[j - 1] + 1,
          previous[j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1),
        ),
      );
    }

    previous = row;
  }

  return previous[b.length];
}

// The option nearest to what was sent, or undefined when none is near. Case, `_`, `-` and spaces are ignored, so
// "Rich_Text" finds "richtext". An option that holds the text, or is held by it, also counts.
export function closestOption(
  received: string,
  options: readonly string[],
): string | undefined {
  const plain = (text: string) => text.toLowerCase().replace(/[\s_-]/g, "");
  const wanted = plain(received);

  if (wanted.length === 0 || wanted.length > 64) return undefined;

  let best: { option: string; score: number } | undefined;

  for (const option of options) {
    const candidate = plain(option);
    const score =
      candidate === wanted
        ? 0
        : candidate.includes(wanted) || wanted.includes(candidate)
          ? // Of two options that hold the text or are held by it, the longer one is nearer.
            1 - candidate.length / 1000
          : distance(wanted, candidate);

    if (best === undefined || score < best.score) best = { option, score };
  }

  return best !== undefined &&
    best.score <= Math.max(2, Math.floor(wanted.length / 3))
    ? best.option
    : undefined;
}

function leafIssues(issue: z.ZodIssue): z.ZodIssue[] {
  return issue.code === "invalid_union"
    ? issue.unionErrors.flatMap((error) => error.issues.flatMap(leafIssues))
    : [issue];
}

function messageOf(issue: z.ZodIssue, input: unknown): string {
  if (
    issue.code === "invalid_union_discriminator" ||
    issue.code === "invalid_enum_value"
  ) {
    const received = valueAt(input, issue.path);
    const options: string[] = [];

    for (const option of issue.options as readonly unknown[]) {
      if (typeof option === "string") options.push(option);
    }

    if (typeof received === "string" && options.length > 0) {
      const closest = closestOption(received, options);
      const shown = JSON.stringify(received.slice(0, 64));

      return closest === undefined
        ? `${shown} is not one of the accepted values. ${issue.message}`
        : `${shown} is not one of the accepted values. Did you mean ${JSON.stringify(closest)}? ${issue.message}`;
    }
  }

  if (
    issue.code === "invalid_union" &&
    issue.message === DEFAULT_UNION_MESSAGE
  ) {
    const reasons = [
      ...new Set(
        leafIssues(issue).map((leaf) => {
          const at = leaf.path.slice(issue.path.length).join(".");

          return at === "" ? leaf.message : `${at}: ${leaf.message}`;
        }),
      ),
    ];

    if (reasons.length > 0) {
      const more = reasons.length - MEMBER_REASONS_MAX;

      return `No accepted shape matched. ${reasons.slice(0, MEMBER_REASONS_MAX).join("; ")}${more > 0 ? `; and ${more} more` : ""}`;
    }
  }

  return issue.message;
}

// `input` is the value that was parsed. Without it, an unknown option is reported with zod's own message.
export function describeIssues(
  issues: readonly z.ZodIssue[],
  input?: unknown,
): ValidationMessage[] {
  return issues.map((issue) => ({
    path: issue.path.join("."),
    message: messageOf(issue, input),
  }));
}
