import {
  convertSvgLogoToPng,
  encodeWithinLimit,
  fitToLongestSide,
  getSvgSize,
} from "./convertSvgLogoToPng";

// the jsdom global has no setImmediate
// eslint-disable-next-line @typescript-eslint/no-var-requires
const { setImmediate: nodeSetImmediate } = require("timers");

const SVG_NS = "http://www.w3.org/2000/svg";

const rootOf = (attributes: string) =>
  new DOMParser().parseFromString(
    `<svg xmlns="${SVG_NS}" ${attributes}></svg>`,
    "image/svg+xml",
  ).documentElement;

describe("getSvgSize", () => {
  it("uses a valid viewBox when there is no width and height", () => {
    expect(getSvgSize(rootOf('viewBox="0 0 200 50"'))).toEqual({
      width: 200,
      height: 50,
    });
  });

  it("prefers an absolute width and height over the viewBox, as a browser does", () => {
    expect(
      getSvgSize(rootOf('viewBox="0 0 100 100" width="300" height="100"')),
    ).toEqual({ width: 300, height: 100 });
  });

  it.each([
    ["only a width", 'width="20"'],
    ["only a height", 'height="20"'],
    ["percentage lengths", 'width="100%" height="100%"'],
    ["a relative unit", 'width="2em" height="2em"'],
    ["a zero width", 'width="0" height="20"'],
  ])("uses the viewBox ratio with %s", (_label, attributes) => {
    expect(getSvgSize(rootOf(`viewBox="0 0 200 50" ${attributes}`))).toEqual({
      width: 200,
      height: 50,
    });
  });

  it("reads a viewBox separated by commas", () => {
    expect(getSvgSize(rootOf('viewBox="0,0,80,40"'))).toEqual({
      width: 80,
      height: 40,
    });
  });

  it.each([
    ["10px", 10],
    ["10", 10],
    ["12pt", 16],
    ["25.4mm", 96],
    ["2.54cm", 96],
    ["1in", 96],
    ["6pc", 96],
    ["101.6Q", 96],
  ])("converts the absolute length %s to %s px", (value, px) => {
    const size = getSvgSize(rootOf(`width="${value}" height="${value}"`));

    expect(size.width).toBeCloseTo(px);
    expect(size.height).toBeCloseTo(px);
  });

  it("falls back to 300 x 150 without any size", () => {
    expect(getSvgSize(rootOf(""))).toEqual({ width: 300, height: 150 });
  });

  it.each([
    ["a zero viewBox size", 'viewBox="0 0 0 50"'],
    ["a negative viewBox size", 'viewBox="0 0 -20 50"'],
    ["a viewBox with three numbers", 'viewBox="0 0 20"'],
    ["a viewBox with text", 'viewBox="0 0 a b"'],
    ["percentage lengths", 'width="100%" height="100%"'],
    ["a relative unit", 'width="2em" height="2em"'],
  ])("falls back to 300 x 150 for %s", (_label, attributes) => {
    expect(getSvgSize(rootOf(attributes))).toEqual({ width: 300, height: 150 });
  });

  it.each([
    ["only a width", 'width="600"', { width: 600, height: 150 }],
    ["only a height", 'height="600"', { width: 300, height: 600 }],
    ["a zero width", 'width="0" height="20"', { width: 300, height: 20 }],
    ["a negative height", 'width="20" height="-5"', { width: 20, height: 150 }],
  ])(
    "keeps the valid side with %s and no viewBox",
    (_label, attributes, size) => {
      expect(getSvgSize(rootOf(attributes))).toEqual(size);
    },
  );

  it.each([
    [
      "uses a CSS width and height",
      'style="width:300px;height:100px"',
      { width: 300, height: 100 },
    ],
    [
      "prefers a CSS size over the attributes",
      'width="50" height="50" style="width:300px;height:100px"',
      { width: 300, height: 100 },
    ],
    [
      "combines a CSS width with a height attribute",
      'height="100" style="width:300px"',
      { width: 300, height: 100 },
    ],
    [
      "uses the viewBox when CSS gives a percentage",
      'width="300" height="100" style="width:100%;height:auto"',
      { width: 100, height: 100 },
    ],
  ])("%s", (_label, attributes, size) => {
    expect(getSvgSize(rootOf(`viewBox="0 0 100 100" ${attributes}`))).toEqual(
      size,
    );
  });

  it.each([
    [
      "uses the measured size for relative units",
      'width="2em" height="3em"',
      { width: 32, height: 48 },
    ],
    [
      "keeps an absolute side and measures the other",
      'width="2em" height="20.5"',
      { width: 32, height: 20.5 },
    ],
    [
      "prefers the viewBox over the measured size",
      'width="2em" height="3em" viewBox="0 0 200 50"',
      { width: 200, height: 50 },
    ],
  ])("%s", (_label, attributes, size) => {
    expect(getSvgSize(rootOf(attributes), { width: 32, height: 48 })).toEqual(
      size,
    );
  });

  it("uses 300 x 150 for a side measured as zero", () => {
    expect(
      getSvgSize(rootOf('width="2em" height="2em"'), { width: 0, height: 0 }),
    ).toEqual({ width: 300, height: 150 });
  });

  it("uses width and height when the viewBox is invalid", () => {
    expect(
      getSvgSize(rootOf('viewBox="0 0 0 0" width="40" height="10"')),
    ).toEqual({ width: 40, height: 10 });
  });
});

describe("fitToLongestSide", () => {
  it("scales the longest side and keeps the ratio", () => {
    expect(fitToLongestSide({ width: 200, height: 50 }, 1024)).toEqual({
      width: 1024,
      height: 256,
    });
    expect(fitToLongestSide({ width: 50, height: 200 }, 512)).toEqual({
      width: 128,
      height: 512,
    });
  });

  it("never returns a side under 1 px", () => {
    expect(fitToLongestSide({ width: 100000, height: 1 }, 1024)).toEqual({
      width: 1024,
      height: 1,
    });
  });
});

describe("encodeWithinLimit", () => {
  const blobOf = (bytes: number) => new Blob([new Uint8Array(bytes)]);

  it("returns the first size that fits", async () => {
    const render = jest.fn(async (side: number) =>
      blobOf(side === 1024 ? 900 : 400),
    );

    const blob = await encodeWithinLimit(render, 500);

    expect(blob.size).toBe(400);
    expect(render.mock.calls.map(([side]) => side)).toEqual([1024, 512]);
  });

  it("rejects when even 256 is too large", async () => {
    const render = jest.fn(async () => blobOf(900));

    await expect(encodeWithinLimit(render, 500)).rejects.toThrow(
      "The PNG is larger than the limit.",
    );
    expect(render).toHaveBeenCalledTimes(3);
  });
});

describe("convertSvgLogoToPng", () => {
  const originalCreate = URL.createObjectURL;
  const originalImage = window.Image;
  const originalToBlob = HTMLCanvasElement.prototype.toBlob;
  const originalGetContext = HTMLCanvasElement.prototype.getContext;

  let images: { crossOrigin: string | null; src: string }[];
  let drawn: { width: number; height: number }[];
  let imageBehaviour: "load" | "error" | "hang";
  let pngBytes: (side: number) => number | null;
  let toBlobThrows: boolean;
  let loadedSvg: string[];
  let naturalSize: { width: number; height: number };

  beforeEach(() => {
    images = [];
    drawn = [];
    loadedSvg = [];
    imageBehaviour = "load";
    toBlobThrows = false;
    pngBytes = () => 100;
    naturalSize = { width: 300, height: 150 };
    URL.createObjectURL = jest.fn(() => "blob:unused");

    class FakeImage {
      _src = "";
      get src() {
        return this._src;
      }
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      crossOrigin: string | null = null;
      get naturalWidth() {
        return naturalSize.width;
      }
      get naturalHeight() {
        return naturalSize.height;
      }
      constructor() {
        images.push(this);
      }
      set src(url: string) {
        this._src = url;
        loadedSvg.push(decodeURIComponent(url.slice(url.indexOf(",") + 1)));
        setTimeout(() => {
          if (imageBehaviour === "load") this.onload?.();
          else if (imageBehaviour === "error") this.onerror?.();
        }, 0);
      }
    }

    // @ts-expect-error test double
    window.Image = FakeImage;
    HTMLCanvasElement.prototype.getContext = jest.fn(() => ({
      drawImage: jest.fn(),
    })) as never;
    HTMLCanvasElement.prototype.toBlob = function (cb: BlobCallback) {
      if (toBlobThrows) throw new DOMException("tainted", "SecurityError");

      drawn.push({ width: this.width, height: this.height });
      const bytes = pngBytes(Math.max(this.width, this.height));

      cb(
        bytes === null
          ? null
          : new Blob([new Uint8Array(bytes)], { type: "image/png" }),
      );
    };
  });

  afterEach(() => {
    URL.createObjectURL = originalCreate;
    window.Image = originalImage;
    HTMLCanvasElement.prototype.toBlob = originalToBlob;
    HTMLCanvasElement.prototype.getContext = originalGetContext;
    jest.useRealTimers();
  });

  const svgFile = (
    body = `<svg xmlns="${SVG_NS}" viewBox="0 0 200 50"><rect width="200" height="50"/></svg>`,
    name = "my.logo.svg",
  ) => new File([body], name, { type: "image/svg+xml" });

  it("returns a file that is not an SVG unchanged", async () => {
    const png = new File(["x"], "logo.png", { type: "image/png" });

    await expect(convertSvgLogoToPng(png, 250)).resolves.toBe(png);
    expect(images).toHaveLength(0);
  });

  it("returns a PNG file named after the original", async () => {
    const result = await convertSvgLogoToPng(svgFile(), 250);

    expect(result).toBeInstanceOf(File);
    expect(result.type).toBe("image/png");
    expect(result.name).toBe("my.logo.png");
  });

  it("draws at 1024 on the longest side and keeps the ratio", async () => {
    await convertSvgLogoToPng(svgFile(), 250);

    expect(drawn).toEqual([{ width: 1024, height: 256 }]);
  });

  it("draws a 3:1 PNG for width 300, height 100 and a square viewBox, and keeps the viewBox and preserveAspectRatio", async () => {
    const body = `<svg xmlns="${SVG_NS}" width="300" height="100" viewBox="0 0 100 100" preserveAspectRatio="none"><rect width="100" height="100"/></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    expect(drawn).toEqual([{ width: 1024, height: 341 }]);
    expect(loadedSvg[0]).toMatch(/viewBox="0 0 100 100"/);
    expect(loadedSvg[0]).toMatch(/preserveAspectRatio="none"/);
    expect(loadedSvg[0]).toMatch(/width="1024"/);
    expect(loadedSvg[0]).toMatch(/height="341"/);
  });

  it("draws at the CSS size, and the root styles do not override the drawn size", async () => {
    const body = `<svg xmlns="${SVG_NS}" style="width:300px;height:100px;fill:red" viewBox="0 0 100 100"><rect width="100" height="100"/></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    const { style } = new DOMParser().parseFromString(
      loadedSvg[0],
      "image/svg+xml",
    ).documentElement;

    expect(drawn).toEqual([{ width: 1024, height: 341 }]);
    expect(style.getPropertyValue("width")).toBe("1024px");
    expect(style.getPropertyPriority("width")).toBe("important");
    expect(style.getPropertyValue("height")).toBe("341px");
    // jsdom does not serialize the priority of the last property that is set
    expect(style.getPropertyValue("fill")).toBe("red");
  });

  it("does not clip an SVG that has only a width", async () => {
    const body = `<svg xmlns="${SVG_NS}" width="600"><rect width="600" height="150"/></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    expect(drawn).toEqual([{ width: 1024, height: 256 }]);
    expect(loadedSvg[loadedSvg.length - 1]).toMatch(/viewBox="0 0 600 150"/);
  });

  it("measures the unchanged SVG when relative units and no viewBox leave the size open", async () => {
    naturalSize = { width: 32, height: 32 };
    const body = `<svg xmlns="${SVG_NS}" width="2em" height="2em"><rect width="32" height="32"/></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    expect(loadedSvg).toHaveLength(2);
    expect(loadedSvg[0]).toMatch(/width="2em"/);
    expect(loadedSvg[0]).not.toMatch(/viewBox/);
    expect(loadedSvg[1]).toMatch(/viewBox="0 0 32 32"/);
    expect(drawn).toEqual([{ width: 1024, height: 1024 }]);
  });

  it("gives the drawn SVG numeric width, height and a viewBox", async () => {
    const body = `<svg xmlns="${SVG_NS}" width="10mm" height="5mm"><rect width="10" height="5"/></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    const drawnSvg = loadedSvg[0];

    expect(drawnSvg).toMatch(/width="1024"/);
    expect(drawnSvg).toMatch(/height="512"/);
    expect(drawnSvg).toMatch(/viewBox="0 0 37\.79\d* 18\.89\d*"/);
  });

  it("steps down to 512 and 256 until the PNG fits", async () => {
    pngBytes = (side) =>
      side === 1024 ? 300 * 1024 : side === 512 ? 260 * 1024 : 100;

    const result = await convertSvgLogoToPng(svgFile(), 250);

    expect(result.size).toBe(100);
    expect(drawn.map((d) => Math.max(d.width, d.height))).toEqual([
      1024, 512, 256,
    ]);
  });

  it("rejects when the PNG never fits", async () => {
    pngBytes = () => 300 * 1024;

    await expect(convertSvgLogoToPng(svgFile(), 250)).rejects.toThrow(
      "The PNG is larger than the limit.",
    );
  });

  it("loads the SVG from a data URL, so the canvas stays clean for foreignObject", async () => {
    const body = `<svg xmlns="${SVG_NS}" viewBox="0 0 10 10"><foreignObject width="10" height="10"><div xmlns="http://www.w3.org/1999/xhtml">é &amp; ü</div></foreignObject></svg>`;

    await convertSvgLogoToPng(svgFile(body), 250);

    expect(images).toHaveLength(1);
    expect(images[0].src).toMatch(/^data:image\/svg\+xml;charset=utf-8,/);
    expect(loadedSvg[0]).toContain("é &amp; ü");
    expect(URL.createObjectURL).not.toHaveBeenCalled();
  });

  describe("text encoding", () => {
    const svgText = (declaration: string) =>
      `${declaration}<svg xmlns="${SVG_NS}" viewBox="0 0 200 50"><text>Café</text></svg>`;
    const fileOf = (bytes: Uint8Array) =>
      new File([bytes], "logo.svg", { type: "image/svg+xml" });

    it.each([
      [
        "a declared single-byte encoding",
        Buffer.from(
          svgText('<?xml version="1.0" encoding="ISO-8859-1"?>'),
          "latin1",
        ),
      ],
      [
        "a declaration with single quotes and spaces",
        Buffer.from(
          svgText("<?xml version='1.0' encoding = 'windows-1252' ?>"),
          "latin1",
        ),
      ],
      [
        "UTF-8 without a declared encoding",
        Buffer.from(svgText('<?xml version="1.0"?>'), "utf8"),
      ],
      [
        "UTF-8 bytes that declare a single-byte encoding",
        Buffer.from(
          svgText('<?xml version="1.0" encoding="ISO-8859-1"?>'),
          "utf8",
        ),
      ],
      [
        "UTF-8 bytes that declare UCS-2",
        Buffer.from(svgText('<?xml version="1.0" encoding="UCS-2"?>'), "utf8"),
      ],
      [
        "UTF-8 bytes that declare UTF-16",
        Buffer.from(svgText('<?xml version="1.0" encoding="UTF-16"?>'), "utf8"),
      ],
      [
        "UTF-16 with a byte order mark",
        Buffer.from(
          `\uFEFF${svgText('<?xml version="1.0" encoding="UTF-16"?>')}`,
          "utf16le",
        ),
      ],
    ])("keeps accented text with %s", async (_label, bytes) => {
      await convertSvgLogoToPng(fileOf(bytes), 250);

      expect(loadedSvg[0]).toContain("Café");
    });

    it.each(["UTF-16", "UCS-2", "unicode"])(
      "still converts single-byte text that declares %s",
      async (encoding) => {
        const bytes = Buffer.from(
          svgText(`<?xml version="1.0" encoding="${encoding}"?>`),
          "latin1",
        );

        await convertSvgLogoToPng(fileOf(bytes), 250);

        expect(loadedSvg[0]).toContain("Caf\uFFFD");
      },
    );
  });

  it.each([
    ["markup that is not XML", "<svg"],
    ["a root that is not svg", '<html xmlns="http://www.w3.org/1999/xhtml"/>'],
    [
      "an svg root outside the SVG namespace",
      '<svg xmlns="http://example.com/x"/>',
    ],
    ["an empty file", ""],
  ])("rejects %s without drawing", async (_label, body) => {
    await expect(convertSvgLogoToPng(svgFile(body), 250)).rejects.toThrow(
      "The file is not a valid SVG.",
    );
    expect(images).toHaveLength(0);
  });

  it("rejects when the image fails to load", async () => {
    imageBehaviour = "error";

    await expect(convertSvgLogoToPng(svgFile(), 250)).rejects.toThrow(
      "The SVG could not be drawn.",
    );
  });

  it("rejects when the canvas is tainted", async () => {
    toBlobThrows = true;

    await expect(convertSvgLogoToPng(svgFile(), 250)).rejects.toMatchObject({
      message: "tainted",
      name: "SecurityError",
    });
  });

  it("rejects when the canvas gives no blob", async () => {
    pngBytes = () => null;

    await expect(convertSvgLogoToPng(svgFile(), 250)).rejects.toThrow(
      "The canvas gave no image.",
    );
  });

  it.each([
    ["draw", 'viewBox="0 0 200 50"'],
    ["measure", 'width="2em" height="2em"'],
  ])(
    "rejects when the browser takes over 10 seconds to %s the SVG",
    async (_label, attributes) => {
      // FileReader needs the real setImmediate, so only the timers are faked.
      jest.useFakeTimers({
        doNotFake: ["setImmediate", "nextTick", "queueMicrotask"],
      });
      imageBehaviour = "hang";

      const promise = convertSvgLogoToPng(
        svgFile(`<svg xmlns="${SVG_NS}" ${attributes}/>`),
        250,
      );
      const assertion = expect(promise).rejects.toThrow(
        "The SVG took too long to draw.",
      );

      // the 10 s timer starts once the file is read and the image is requested
      while (images.length === 0) {
        await new Promise((resolve) => nodeSetImmediate(resolve));
      }

      await jest.advanceTimersByTimeAsync(10_000);
      await assertion;
      expect(images).toHaveLength(1);
    },
  );
});
