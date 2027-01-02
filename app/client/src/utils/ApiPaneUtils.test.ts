import { POST_BODY_FORMAT_OPTIONS } from "PluginActionEditor/constants/CommonApiConstants";
import {
  getContentTypeHeaderValue,
  getIndextoUpdate,
  parseUrlForQueryParams,
} from "utils/ApiPaneUtils";

describe("api pane header insertion or removal", () => {
  describe("index for header needs to be returned", () => {
    test("it gives correct index", () => {
      const headers = [
        { key: "content-type", value: "application/json" },
        { key: "", value: "" },
        { key: "", value: "" },
        { key: "", value: "" },
      ];
      const headerIndex = 0;

      expect(getIndextoUpdate(headers, headerIndex)).toEqual(headerIndex);
      const headers2 = [
        { key: "", value: "" },
        { key: "", value: "" },
        { key: "", value: "" },
      ];
      const headerIndex2 = -1;

      expect(getIndextoUpdate(headers2, headerIndex2)).toEqual(0);

      const headers3 = [
        { key: "abc", value: "abc" },
        { key: "def", value: "def" },
        { key: "ghi", value: "ghi" },
      ];
      const headerIndex3 = -1;

      expect(getIndextoUpdate(headers3, headerIndex3)).toEqual(headers3.length);
    });
  });
});

describe("Api pane query parameters parsing", () => {
  test("It gives correct query parameters", () => {
    const url1 = "user?q=2&b='Auth=xyz'";
    const params1 = [
      { key: "q", value: "2" },
      { key: "b", value: "'Auth=xyz'" },
    ];

    expect(parseUrlForQueryParams(url1)).toEqual(params1);
    const url2 = "/user?q=2&b='Auth=xyz'";

    expect(parseUrlForQueryParams(url2)).toEqual(params1);
    const url3 = "user?q=2&b={{Api1.data.isLatest ? 'v1' : 'v2'}}";
    const params2 = [
      { key: "q", value: "2" },
      { key: "b", value: "{{Api1.data.isLatest ? 'v1' : 'v2'}}" },
    ];

    expect(parseUrlForQueryParams(url3)).toEqual(params2);
    const url4 = "";
    const params3 = [
      { key: "", value: "" },
      { key: "", value: "" },
    ];

    expect(parseUrlForQueryParams(url4)).toEqual(params3);
    const url5 = "/";

    expect(parseUrlForQueryParams(url5)).toEqual(params3);
  });

  test("It keeps every dynamic segment in a single query param value", () => {
    expect(
      parseUrlForQueryParams(
        "https://api.example.com/search?range={{Input1.text}}-{{Input2.text}}&page=1",
      ),
    ).toEqual([
      { key: "range", value: "{{Input1.text}}-{{Input2.text}}" },
      { key: "page", value: "1" },
    ]);
  });

  test("It keeps a literal tilde in a query param value", () => {
    expect(
      parseUrlForQueryParams("https://api.example.com/search?q=~john&page=1"),
    ).toEqual([
      { key: "q", value: "~john" },
      { key: "page", value: "1" },
    ]);
  });

  test("It keeps literal private-use characters beside a binding", () => {
    expect(
      parseUrlForQueryParams(
        "https://api.example.com/search?a={{Input1.text}}&b=\uE0000\uE001",
      ),
    ).toEqual([
      { key: "a", value: "{{Input1.text}}" },
      { key: "b", value: "\uE0000\uE001" },
    ]);
  });

  test("It keeps a long private-use run beside a binding", () => {
    const literal = "\uE000".repeat(32768);

    expect(
      parseUrlForQueryParams(
        `https://api.example.com/search?a={{Input1.text}}&b=${literal}`,
      ),
    ).toEqual([
      { key: "a", value: "{{Input1.text}}" },
      { key: "b", value: literal },
    ]);
  });

  test("It keeps a query param without a value", () => {
    expect(
      parseUrlForQueryParams("https://api.example.com/items?pretty&x=1"),
    ).toEqual([
      { key: "pretty", value: "" },
      { key: "x", value: "1" },
    ]);
  });
});

describe("API Body Format Test", () => {
  it("it checks whether selected body format is as per the content-type header or not", () => {
    const headers = [
      {
        key: "Content-Type",
        value: "application/x-www-form-urlencoded",
      },
    ];

    expect(getContentTypeHeaderValue(headers)).toEqual(
      POST_BODY_FORMAT_OPTIONS.FORM_URLENCODED,
    );
  });
});
