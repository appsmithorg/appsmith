import { isAllowedDocumentationURL } from "./URLUtils";

describe("isAllowedDocumentationURL", () => {
  it.each([
    "https://docs.example.com/lib",
    "http://docs.example.com/lib#section",
    "HTTPS://docs.example.com/lib",
  ])("allows the absolute http or https URL %s", (value) => {
    expect(isAllowedDocumentationURL(value)).toBe(true);
  });

  it.each([
    "javascript:void(0)",
    " javascript:void(0)",
    "JaVaScRiPt:void(0)",
    "java\tscript:void(0)",
    "data:text/html,hello",
    "vbscript:msgbox",
    "ftp://files.example.com/lib",
    "/relative/docs",
    "docs.example.com",
    "",
    "   ",
  ])("refuses %p", (value) => {
    expect(isAllowedDocumentationURL(value)).toBe(false);
  });

  it.each([undefined, null, 42, {}])("refuses the non-string %p", (value) => {
    expect(isAllowedDocumentationURL(value)).toBe(false);
  });
});
