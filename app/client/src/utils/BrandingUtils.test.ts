import type React from "react";
import { toast } from "@appsmith/ads";

import { faivconImageValidator, logoImageValidator } from "./BrandingUtils";

jest.mock("@appsmith/ads", () => ({
  ...jest.requireActual("@appsmith/ads"),
  toast: { show: jest.fn() },
}));

const showMock = toast.show as jest.Mock;

const changeEventFor = (file: File) =>
  ({
    target: { files: [file] },
  }) as unknown as React.ChangeEvent<HTMLInputElement>;

describe("logoImageValidator", () => {
  const originalCreateObjectURL = window.URL.createObjectURL;

  beforeEach(() => {
    showMock.mockClear();
    window.URL.createObjectURL = jest.fn(() => "blob:logo");
  });

  afterEach(() => {
    window.URL.createObjectURL = originalCreateObjectURL;
  });

  it("accepts an SVG logo without a toast", () => {
    const svg = new File(["<svg></svg>"], "logo.svg", {
      type: "image/svg+xml",
    });
    const callback = jest.fn();

    logoImageValidator(changeEventFor(svg), callback);

    expect(callback).toHaveBeenCalledTimes(1);
    expect(showMock).not.toHaveBeenCalled();
  });

  it("rejects a GIF logo and names PNG, JPG and SVG", () => {
    const gif = new File(["GIF89a"], "logo.gif", { type: "image/gif" });
    const callback = jest.fn();

    const result = logoImageValidator(changeEventFor(gif), callback);

    expect(result).toBe(false);
    expect(callback).not.toHaveBeenCalled();
    expect(showMock).toHaveBeenCalledWith(
      "Uploaded file must be in .PNG, .JPG or .SVG format",
      { kind: "error" },
    );
  });
});

describe("faivconImageValidator", () => {
  beforeEach(() => {
    showMock.mockClear();
  });

  it("rejects an SVG favicon", () => {
    const svg = new File(["<svg></svg>"], "favicon.svg", {
      type: "image/svg+xml",
    });
    const callback = jest.fn();

    const result = faivconImageValidator(changeEventFor(svg), callback);

    expect(result).toBe(false);
    expect(callback).not.toHaveBeenCalled();
    expect(showMock).toHaveBeenCalledWith(
      "Uploaded file must be in .ICO, .PNG, and .JPG formats",
      { kind: "error" },
    );
  });
});
