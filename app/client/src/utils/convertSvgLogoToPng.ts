export const SVG_MIME_TYPE = "image/svg+xml";

/** Longest side of the PNG, in pixels. A larger PNG is tried first. */
export const SIZE_STEPS = [1024, 512, 256];

const SVG_NAMESPACE = "http://www.w3.org/2000/svg";
const DEFAULT_SIZE = { width: 300, height: 150 };
const CONVERSION_TIMEOUT_MS = 10_000;

const PIXELS_PER_UNIT: Record<string, number> = {
  px: 1,
  pt: 96 / 72,
  mm: 96 / 25.4,
  cm: 96 / 2.54,
  in: 96,
};

interface Size {
  width: number;
  height: number;
}

type SvgRoot = Element & ElementCSSInlineStyle;

const isPositive = (value: number) => Number.isFinite(value) && value > 0;

/** Reads an absolute length (px, pt, mm, cm, in or no unit) as pixels. */
const parseAbsoluteLength = (value: string | null): number | null => {
  const match =
    /^\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?)\s*(px|pt|mm|cm|in)?\s*$/i.exec(
      value ?? "",
    );

  if (!match) return null;

  const pixels =
    Number(match[1]) * PIXELS_PER_UNIT[(match[2] ?? "px").toLowerCase()];

  return isPositive(pixels) ? pixels : null;
};

const parseViewBox = (value: string | null): Size | null => {
  const parts = (value ?? "").trim().split(/[\s,]+/);

  if (parts.length !== 4) return null;

  const numbers = parts.map(Number);
  const [, , width, height] = numbers;

  return numbers.every(Number.isFinite) &&
    isPositive(width) &&
    isPositive(height)
    ? { width, height }
    : null;
};

/** A side in pixels. The style attribute wins over the width or height attribute. */
const readSide = (root: SvgRoot, side: "width" | "height") =>
  parseAbsoluteLength(
    root.style.getPropertyValue(side) || root.getAttribute(side),
  );

/**
 * Size of the SVG by the CSS sizing rules: an absolute width and height when
 * both are valid, else the viewBox. Without a viewBox, a missing side is 300
 * wide or 150 high.
 */
export const getSvgSize = (root: SvgRoot): Size => {
  const width = readSide(root, "width");
  const height = readSide(root, "height");

  if (width !== null && height !== null) return { width, height };

  return (
    parseViewBox(root.getAttribute("viewBox")) ?? {
      width: width ?? DEFAULT_SIZE.width,
      height: height ?? DEFAULT_SIZE.height,
    }
  );
};

/** Scales the size so the longest side is `longest`. A side is never under 1. */
export const fitToLongestSide = (size: Size, longest: number): Size => {
  const scale = longest / Math.max(size.width, size.height);

  return {
    width: Math.max(1, Math.round(size.width * scale)),
    height: Math.max(1, Math.round(size.height * scale)),
  };
};

/**
 * Renders at each size step until the PNG is within `maxBytes`. Rejects when
 * the smallest step is still too large.
 */
export const encodeWithinLimit = async (
  render: (longestSide: number) => Promise<Blob>,
  maxBytes: number,
): Promise<Blob> => {
  for (const longestSide of SIZE_STEPS) {
    const blob = await render(longestSide);

    if (blob.size <= maxBytes) return blob;
  }

  throw new Error("The PNG is larger than the limit.");
};

const readText = async (file: Blob): Promise<string> =>
  new Promise((resolve, reject) => {
    const reader = new FileReader();

    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(new Error("The file could not be read."));
    reader.readAsText(file);
  });

const parseSvg = (text: string): SvgRoot => {
  const doc = new DOMParser().parseFromString(text, SVG_MIME_TYPE);
  const root = doc.documentElement;

  if (
    !root ||
    doc.getElementsByTagName("parsererror").length > 0 ||
    root.localName !== "svg" ||
    root.namespaceURI !== SVG_NAMESPACE
  ) {
    throw new Error("The file is not a valid SVG.");
  }

  return root;
};

/**
 * Gives the root numeric width and height, so that every browser has a size to
 * draw with, and a viewBox when it has none, so the content scales. The parsed
 * tree is never inserted in the page.
 */
const prepareSvg = (root: SvgRoot): { svg: string; size: Size } => {
  const size = getSvgSize(root);
  const start = fitToLongestSide(size, SIZE_STEPS[0]);

  if (!parseViewBox(root.getAttribute("viewBox"))) {
    root.setAttribute("viewBox", `0 0 ${size.width} ${size.height}`);
  }

  root.setAttribute("width", String(start.width));
  root.setAttribute("height", String(start.height));
  // CSS in the file overrides the attributes, unless this is important.
  root.style.setProperty("width", `${start.width}px`, "important");
  root.style.setProperty("height", `${start.height}px`, "important");

  return { svg: new XMLSerializer().serializeToString(root), size };
};

const loadImage = async (url: string): Promise<HTMLImageElement> =>
  new Promise((resolve, reject) => {
    // crossOrigin is never set. The source is a data: URL, so the canvas stays
    // clean even when the SVG holds a foreignObject.
    const image = new Image();

    image.onload = () => resolve(image);
    image.onerror = () => reject(new Error("The SVG could not be drawn."));
    image.src = url;
  });

const drawToPng = async (
  image: HTMLImageElement,
  { height, width }: Size,
): Promise<Blob> =>
  new Promise((resolve, reject) => {
    const canvas = document.createElement("canvas");

    canvas.width = width;
    canvas.height = height;

    const context = canvas.getContext("2d");

    if (!context) {
      reject(new Error("The canvas is not available."));

      return;
    }

    try {
      context.drawImage(image, 0, 0, width, height);
      // A tainted canvas throws here.
      canvas.toBlob((blob) => {
        if (blob) resolve(blob);
        else reject(new Error("The canvas gave no image."));
      }, "image/png");
    } catch (error) {
      reject(error);
    }
  });

const pngName = (name: string) => `${name.replace(/\.[^./\\]*$/, "")}.png`;

/**
 * Turns a picked SVG into a PNG in the browser, through an `<img>` and a
 * canvas, so no script runs and no outside file loads. A file that is not an
 * SVG comes back unchanged.
 */
export const convertSvgLogoToPng = async (
  file: File,
  maxSizeKB: number,
): Promise<File> => {
  if (file.type !== SVG_MIME_TYPE) return file;

  const { size, svg } = prepareSvg(parseSvg(await readText(file)));
  const url = `data:${SVG_MIME_TYPE};charset=utf-8,${encodeURIComponent(svg)}`;
  let timer: ReturnType<typeof setTimeout> | undefined;

  try {
    const timeout = new Promise<never>((_resolve, reject) => {
      timer = setTimeout(
        () => reject(new Error("The SVG took too long to draw.")),
        CONVERSION_TIMEOUT_MS,
      );
    });
    const convert = async () => {
      const image = await loadImage(url);

      return encodeWithinLimit(
        async (longestSide) =>
          drawToPng(image, fitToLongestSide(size, longestSide)),
        maxSizeKB * 1024,
      );
    };
    const png = await Promise.race([convert(), timeout]);

    return new File([png], pngName(file.name), { type: "image/png" });
  } finally {
    clearTimeout(timer);
  }
};
