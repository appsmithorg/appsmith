import type CodeMirror from "codemirror";
import CodemirrorTernService from "../CodemirrorTernService";

const editor = {} as CodeMirror.Editor;

function answerContextQueryWith(url: string) {
  jest
    .spyOn(CodemirrorTernService, "request")
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    .mockImplementation((_cm: any, _query: any, callback: any) => {
      callback(null, { type: "fn()", doc: "Returns a number", url });
    });
}

describe("documentation links in the code editor", () => {
  let openSpy: jest.SpyInstance;
  let tooltipSpy: jest.SpyInstance;

  beforeEach(() => {
    openSpy = jest.spyOn(window, "open").mockImplementation(() => null);
    tooltipSpy = jest
      .spyOn(CodemirrorTernService, "tempTooltip")
      .mockImplementation(() => undefined);
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("opens an https documentation URL from the docs shortcut", () => {
    answerContextQueryWith("https://docs.example.com/fn");

    CodemirrorTernService.showDocs(editor);

    expect(openSpy).toHaveBeenCalledWith(
      "https://docs.example.com/fn",
      "_blank",
      "noopener,noreferrer",
    );
  });

  it.each(["javascript:void(0)", "data:text/html,hello", "/relative/docs"])(
    "does NOT open the documentation URL %s from the docs shortcut",
    (url) => {
      answerContextQueryWith(url);

      CodemirrorTernService.showDocs(editor);

      expect(openSpy).not.toHaveBeenCalled();
    },
  );

  it("adds a [docs] link for an https documentation URL to the context tooltip", () => {
    answerContextQueryWith("https://docs.example.com/fn");

    CodemirrorTernService.showType(editor);

    const tip = tooltipSpy.mock.calls[0][1] as HTMLElement;
    const link = tip.querySelector("a");

    expect(link?.getAttribute("href")).toBe("https://docs.example.com/fn");
    expect(link?.getAttribute("rel")).toBe("noopener noreferrer");
  });

  it.each(["javascript:void(0)", "data:text/html,hello", "/relative/docs"])(
    "does NOT add a [docs] link for the documentation URL %s to the context tooltip",
    (url) => {
      answerContextQueryWith(url);

      CodemirrorTernService.showType(editor);

      const tip = tooltipSpy.mock.calls[0][1] as HTMLElement;

      expect(tip.querySelector("a")).toBeNull();
      expect(tip.textContent).toContain("Returns a number");
    },
  );
});
