import type { BannerBodyNode } from "./parseBannerBody";
import { isSafeBannerUrl, parseBannerBody } from "./parseBannerBody";

const T = (text: string): BannerBodyNode => ({ type: "text", text });
const B = (text: string): BannerBodyNode => ({ type: "bold", text });
const L = (text: string, url: string): BannerBodyNode => ({
  type: "link",
  text,
  url,
});

describe("parseBannerBody", () => {
  it.each<[string, string | null | undefined, BannerBodyNode[]]>([
    ["null", null, []],
    ["undefined", undefined, []],
    ["empty string", "", []],
    ["plain text", "plain", [T("plain")]],
    ["bold in text", "a **b** c", [T("a "), B("b"), T(" c")]],
    [
      "link in text",
      "see [docs](https://x.io/a?b=1)",
      [T("see "), L("docs", "https://x.io/a?b=1")],
    ],
    ["uppercase scheme", "[up](HTTP://x.io)", [L("up", "HTTP://x.io")]],
    ["line breaks", "line1\nline2\r\nline3", [T("line1 line2 line3")]],
    [
      "link inside bold stays literal",
      "**[a](https://x.io)**",
      [B("[a](https://x.io)")],
    ],
    [
      "bold inside link label stays literal",
      "[**a**](https://x.io)",
      [L("**a**", "https://x.io")],
    ],
    ["unmatched bold marker", "a ** b", [T("a ** b")]],
    ["unclosed link label", "a [b c", [T("a [b c")]],
    ["unclosed link url", "a [b](c", [T("a [b](c")]],
    ["empty bold", "****", [T("****")]],
    ["javascript url", "[x](javascript:evil)", [T("x")]],
    [
      "javascript url with parentheses",
      "[x](javascript:alert(1))",
      [T("[x](javascript:alert(1))")],
    ],
    ["data url", "[x](data:text/html,hi)", [T("x")]],
    ["protocol-relative url", "[x](//evil.io)", [T("x")]],
    ["relative url", "[x](/local)", [T("x")]],
    ["mailto url", "[x](mailto:a@b.c)", [T("x")]],
    [
      "html tag",
      "<img src=x onerror=alert(1)>",
      [T("<img src=x onerror=alert(1)>")],
    ],
    [
      "script tag then bold",
      "<script>alert(1)</script> **b**",
      [T("<script>alert(1)</script> "), B("b")],
    ],
  ])("parses %s", (_name, input, expected) => {
    expect(parseBannerBody(input)).toEqual(expected);
  });

  it.each(["[x](javascript:evil)", "[x](javascript:alert(1))"])(
    "never emits a link node for %s",
    (body) => {
      const nodes = parseBannerBody(body);

      expect(nodes.some((node) => node.type === "link")).toBe(false);
    },
  );
});

describe("isSafeBannerUrl", () => {
  it.each([
    null,
    undefined,
    "",
    " https://x.io",
    "javascript:alert(1)",
    "ftp://x.io",
  ])("rejects %p", (url) => {
    expect(isSafeBannerUrl(url)).toBe(false);
  });

  it.each(["https://x.io", "http://x.io"])("accepts %p", (url) => {
    expect(isSafeBannerUrl(url)).toBe(true);
  });
});
