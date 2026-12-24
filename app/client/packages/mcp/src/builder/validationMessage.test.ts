import { z } from "zod";
import { widgetSpecSchema } from "./schema.js";
import { closestOption, describeIssues } from "./validationMessage.js";

function issuesOf(schema: z.ZodTypeAny, input: unknown) {
  const parsed = schema.safeParse(input);

  if (parsed.success) throw new Error("the input parsed");

  return describeIssues(parsed.error.issues, input);
}

describe("closestOption", () => {
  const options = ["text", "input", "richtext", "currencyinput", "table"];

  it.each([
    ["inputt", "input"],
    ["Rich_Text", "richtext"],
    ["rich text editor", "richtext"],
    ["tabel", "table"],
  ])("finds %s", (received, expected) => {
    expect(closestOption(received, options)).toBe(expected);
  });

  it("names nothing when no option is near", () => {
    expect(closestOption("spreadsheet", options)).toBeUndefined();
    expect(closestOption("", options)).toBeUndefined();
  });
});

describe("describeIssues", () => {
  it("suggests the nearest widget type", () => {
    const [issue] = issuesOf(widgetSpecSchema, { type: "inputt", name: "A" });

    expect(issue.path).toBe("type");
    expect(issue.message).toContain('"inputt" is not one of the accepted');
    expect(issue.message).toContain('Did you mean "input"?');
    expect(issue.message).toContain("'richtext'");
  });

  it("keeps zod's message when the input is not given", () => {
    const parsed = widgetSpecSchema.safeParse({ type: "inputt", name: "A" });

    expect(
      describeIssues(parsed.success ? [] : parsed.error.issues)[0].message,
    ).not.toContain("Did you mean");
  });

  it("suggests the nearest enum value", () => {
    const [issue] = issuesOf(z.object({ method: z.enum(["GET", "POST"]) }), {
      method: "get",
    });

    expect(issue.message).toContain('Did you mean "GET"?');
  });

  it("says why no shape of a union matched", () => {
    const schema = z.object({
      value: z.union([
        z.object({ literal: z.string() }).strict(),
        z.object({ widget: z.string(), property: z.string() }).strict(),
      ]),
    });
    const [issue] = issuesOf(schema, { value: { widget: "A" } });

    expect(issue.path).toBe("value");
    expect(issue.message).toContain("No accepted shape matched.");
    expect(issue.message).toContain("property: Required");
  });

  it("keeps a union's own message", () => {
    const schema = z.union([z.string(), z.number()], {
      errorMap: () => ({ message: "expected text or a number" }),
    });

    expect(issuesOf(schema, true)[0].message).toBe("expected text or a number");
  });
});
