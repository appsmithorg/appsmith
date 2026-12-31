import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { fireEvent, render, waitFor } from "@testing-library/react";
import { toast } from "@appsmith/ads";

import { convertSvgLogoToPng } from "utils/convertSvgLogoToPng";
import { ImageInput } from "./ImageInput";

jest.mock("utils/convertSvgLogoToPng", () => ({
  ...jest.requireActual("utils/convertSvgLogoToPng"),
  convertSvgLogoToPng: jest.fn(),
}));

const convert = convertSvgLogoToPng as jest.Mock;

// jsdom cannot hold a file path in `value`, so record what is assigned to it.
const watchValue = (input: HTMLInputElement) => {
  const assigned: string[] = [];

  Object.defineProperty(input, "value", {
    configurable: true,
    get: () => "",
    set: (next: string) => {
      assigned.push(next);
    },
  });

  return assigned;
};

jest.mock("ee/utils/airgapHelpers", () => ({
  getAssetUrl: (url: string) => url,
}));

const fileInput = (container: HTMLElement) =>
  container.querySelector("input[type=file]");

describe("ImageInput", () => {
  it("limits the file picker to the given accept list", () => {
    const { container } = render(<ImageInput accept=".jpeg,.jpg,.png" />);

    expect(fileInput(container)).toHaveAttribute("accept", ".jpeg,.jpg,.png");
  });

  it("accepts any image when no accept list is given", () => {
    const { container } = render(<ImageInput />);

    expect(fileInput(container)).toHaveAttribute("accept", "image/*");
  });

  describe("picking an SVG", () => {
    const validate = (
      e: React.ChangeEvent<HTMLInputElement>,
      callback?: (e: React.ChangeEvent<HTMLInputElement>) => void,
    ) => callback?.(e);
    const svg = new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" });
    const png = new File(["png"], "logo.png", { type: "image/png" });
    const previewSrc = (container: HTMLElement) =>
      container.querySelector("img[alt=Preview]")?.getAttribute("src");
    let toastShow: jest.SpyInstance;

    beforeEach(() => {
      convert.mockReset();
      toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
    });

    afterEach(() => {
      toastShow.mockRestore();
    });

    it("converts it with the 2 MB limit and passes only the PNG to onChange and the preview", async () => {
      convert.mockResolvedValue(png);
      const onChange = jest.fn();
      const { container } = render(
        <ImageInput onChange={onChange} validate={validate} />,
      );

      fireEvent.change(fileInput(container) as HTMLInputElement, {
        target: { files: [svg] },
      });

      await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
      expect(convert).toHaveBeenCalledWith(svg, 2048);
      expect(onChange.mock.calls[0][0]).toBe(png);
      await waitFor(
        () => expect(previewSrc(container)).toMatch(/^data:image\/png/),
        { timeout: 5000 },
      );
    });

    it("keeps the earlier logo and shows a toast when the conversion fails", async () => {
      convert.mockRejectedValue(new Error("bad"));
      const onChange = jest.fn();
      const { container } = render(
        <ImageInput
          onChange={onChange}
          validate={validate}
          value="/api/v1/assets/earlier"
        />,
      );

      const assigned = watchValue(fileInput(container) as HTMLInputElement);

      fireEvent.change(fileInput(container) as HTMLInputElement, {
        target: { files: [svg] },
      });

      await waitFor(() => expect(toastShow).toHaveBeenCalledTimes(1));
      expect(toastShow).toHaveBeenCalledWith(
        "This SVG could not be converted to an image. Upload a PNG or JPG instead.",
        { kind: "error" },
      );
      expect(onChange).not.toHaveBeenCalled();
      expect(previewSrc(container)).toBe("/api/v1/assets/earlier");
      // the same file can be picked again
      expect(assigned).toContain("");
    });
  });
});
