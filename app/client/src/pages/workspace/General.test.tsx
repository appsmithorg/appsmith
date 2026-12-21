import React from "react";
import "@testing-library/jest-dom";
import { render } from "test/testUtils";
import { fireEvent, waitFor } from "@testing-library/react";
import { toast } from "@appsmith/ads";
import { uploadWorkspaceLogo } from "ee/actions/workspaceActions";
import { convertSvgLogoToPng } from "utils/convertSvgLogoToPng";
import { GeneralSettings } from "./General";

jest.mock("utils/convertSvgLogoToPng", () => ({
  ...jest.requireActual("utils/convertSvgLogoToPng"),
  convertSvgLogoToPng: jest.fn(),
}));

jest.mock("ee/actions/workspaceActions", () => ({
  ...jest.requireActual("ee/actions/workspaceActions"),
  uploadWorkspaceLogo: jest.fn(() => ({ type: "UPLOAD_WORKSPACE_LOGO_TEST" })),
}));

const convert = convertSvgLogoToPng as jest.Mock;
const upload = uploadWorkspaceLogo as unknown as jest.Mock;
const svg = new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" });
const png = new File(["png"], "logo.png", { type: "image/png" });

const fileInput = (container: HTMLElement) =>
  container.querySelector('input[type="file"]') as HTMLInputElement;
const uploadForm = (container: HTMLElement) =>
  container.querySelector(".button-wrapper") as HTMLElement;

describe("GeneralSettings", () => {
  const originalCreateObjectURL = window.URL.createObjectURL;
  const originalRevokeObjectURL = window.URL.revokeObjectURL;
  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    convert.mockReset();
    upload.mockClear();
    window.URL.createObjectURL = jest.fn(() => "blob:logo");
    window.URL.revokeObjectURL = jest.fn();
    toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
  });

  afterEach(() => {
    toastShow.mockRestore();
  });

  // afterAll: the picker still revokes its preview while each test is cleaned up
  afterAll(() => {
    window.URL.createObjectURL = originalCreateObjectURL;
    window.URL.revokeObjectURL = originalRevokeObjectURL;
  });

  it("offers SVG in the workspace logo picker", () => {
    const { container } = render(<GeneralSettings />);

    expect(fileInput(container)).toHaveAttribute(
      "accept",
      ".jpeg,.jpg,.png,.svg,.ico",
    );
  });

  it("converts a picked SVG with the 250 KB limit and uploads only the PNG", async () => {
    convert.mockResolvedValue(png);
    const { container } = render(<GeneralSettings />);

    fireEvent.change(fileInput(container), { target: { files: [svg] } });

    await waitFor(() => expect(upload).toHaveBeenCalledTimes(1));
    expect(convert).toHaveBeenCalledWith(svg, 250);
    expect(upload.mock.calls[0][0].logo).toBe(png);
    // the picked SVG is never previewed: only the PNG gets a Blob URL
    expect(window.URL.createObjectURL).toHaveBeenCalledTimes(1);
    expect((window.URL.createObjectURL as jest.Mock).mock.calls[0][0]).toBe(
      png,
    );
  });

  it("shows a toast, uploads nothing and resets the picker when the conversion fails", async () => {
    convert.mockRejectedValue(new Error("bad"));
    const { container } = render(<GeneralSettings />);

    fireEvent.change(fileInput(container), { target: { files: [svg] } });
    expect(uploadForm(container).style.display).toBe("none");

    await waitFor(() => expect(toastShow).toHaveBeenCalledTimes(1));
    expect(toastShow).toHaveBeenCalledWith(
      "This SVG could not be converted to an image. Upload a PNG or JPG instead.",
      { kind: "error" },
    );
    expect(upload).not.toHaveBeenCalled();
    expect(uploadForm(container).style.display).toBe("flex");
  });
});
