import "@testing-library/jest-dom/extend-expect";
import React from "react";
import { fireEvent, render, waitFor } from "@testing-library/react";
import { toast } from "@appsmith/ads";
import { useForm } from "react-hook-form";

import SettingsForm from "./SettingsForm";
import type { Inputs } from "./BrandingPage";
import { convertSvgLogoToPng } from "utils/convertSvgLogoToPng";

jest.mock("utils/convertSvgLogoToPng", () => ({
  ...jest.requireActual("utils/convertSvgLogoToPng"),
  convertSvgLogoToPng: jest.fn(),
}));

jest.mock("utils/hooks/useFeatureFlag", () => ({
  useFeatureFlag: () => false,
}));

jest.mock("ee/pages/AdminSettings/Branding/useBrandingForm", () => ({
  useBrandingForm: () => ({ onSubmit: jest.fn() }),
}));

jest.mock("ee/utils/airgapHelpers", () => ({
  getAssetUrl: (url: string) => url,
}));

const defaultValues: Inputs = {
  brandColors: {
    primary: "#E15615",
    background: "#F1F5F9",
    font: "#FFFFFF",
    hover: "#C24A10",
    disabled: "#FCE6DC",
  },
  brandLogo: "logo.png",
  brandFavicon: "favicon.ico",
};

function Harness() {
  const form = useForm<Inputs>({ defaultValues });

  return (
    <SettingsForm
      control={form.control}
      defaultValues={defaultValues}
      formState={form.formState}
      handleSubmit={form.handleSubmit}
      reset={form.reset}
      resetField={form.resetField}
      setValue={form.setValue}
      values={defaultValues}
    />
  );
}

const convert = convertSvgLogoToPng as jest.Mock;
const svg = new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" });
const png = new File(["png"], "logo.png", { type: "image/png" });

const getInput = (container: HTMLElement, name: "logo" | "favicon") =>
  container.querySelector(
    `.t--settings-brand-${name}-input input[type=file]`,
  ) as HTMLInputElement;

const previewSrc = (container: HTMLElement, name: "logo" | "favicon") =>
  container
    .querySelector(`.t--settings-brand-${name}-input img[alt=Preview]`)
    ?.getAttribute("src");

describe("SettingsForm", () => {
  const originalCreateObjectURL = window.URL.createObjectURL;
  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    convert.mockReset();
    window.URL.createObjectURL = jest.fn(() => "blob:logo");
    toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
  });

  afterEach(() => {
    window.URL.createObjectURL = originalCreateObjectURL;
    toastShow.mockRestore();
  });

  it("limits the logo file picker to JPEG, PNG and SVG", () => {
    const { container } = render(<Harness />);

    expect(getInput(container, "logo")).toHaveAttribute(
      "accept",
      "image/jpeg,image/png,image/svg+xml",
    );
  });

  it("shows the PNG made from a picked SVG as the logo preview", async () => {
    convert.mockResolvedValue(png);
    const { container } = render(<Harness />);

    fireEvent.change(getInput(container, "logo"), {
      target: { files: [svg] },
    });

    await waitFor(
      () => expect(previewSrc(container, "logo")).toMatch(/^data:image\/png/),
      { timeout: 5000 },
    );
    expect(convert).toHaveBeenCalledWith(svg, 2048);
  });

  it("keeps the saved logo and shows a toast when the SVG cannot be converted", async () => {
    convert.mockRejectedValue(new Error("bad"));
    const { container } = render(<Harness />);

    fireEvent.change(getInput(container, "logo"), {
      target: { files: [svg] },
    });

    await waitFor(() => expect(toastShow).toHaveBeenCalledTimes(1));
    expect(previewSrc(container, "logo")).toBe("logo.png");
  });

  it("still rejects an SVG favicon without converting it", () => {
    const { container } = render(<Harness />);

    fireEvent.change(getInput(container, "favicon"), {
      target: { files: [svg] },
    });

    expect(toastShow).toHaveBeenCalledWith(
      "Uploaded file must be in .ICO, .PNG, and .JPG formats",
      { kind: "error" },
    );
    expect(convert).not.toHaveBeenCalled();
    expect(previewSrc(container, "favicon")).toBe("favicon.ico");
  });
});
