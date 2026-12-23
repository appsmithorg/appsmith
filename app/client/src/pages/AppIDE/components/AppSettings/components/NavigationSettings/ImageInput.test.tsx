import React from "react";
import "@testing-library/jest-dom";
import { render } from "test/testUtils";
import { act, fireEvent, waitFor } from "@testing-library/react";
import { toast } from "@appsmith/ads";
import { useDispatch } from "react-redux";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import { convertSvgLogoToPng } from "utils/convertSvgLogoToPng";
import ImageInput from "./ImageInput";
import { logoImageValidation } from "./utils";

jest.mock("utils/convertSvgLogoToPng", () => ({
  ...jest.requireActual("utils/convertSvgLogoToPng"),
  convertSvgLogoToPng: jest.fn(),
}));

const convert = convertSvgLogoToPng as jest.Mock;
const svg = new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" });
const png = new File(["png"], "logo.png", { type: "image/png" });

const fileInput = (container: HTMLElement) =>
  container.querySelector('input[type="file"]') as HTMLInputElement;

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

describe("ImageInput", () => {
  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    convert.mockReset();
    toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
  });

  afterEach(() => {
    toastShow.mockRestore();
  });

  it("offers SVG in the navigation logo picker", () => {
    const { container } = render(<ImageInput />);

    expect(fileInput(container)).toHaveAttribute(
      "accept",
      "image/jpeg, image/png, image/svg+xml",
    );
  });

  it("converts a picked SVG with the 1 MB limit and passes only the PNG to onChange", async () => {
    convert.mockResolvedValue(png);
    const onChange = jest.fn();
    const { container } = render(
      <ImageInput onChange={onChange} validate={logoImageValidation} />,
    );

    const assigned = watchValue(fileInput(container));

    fireEvent.change(fileInput(container), { target: { files: [svg] } });

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    // the same file can be picked again
    expect(assigned).toContain("");
    expect(convert).toHaveBeenCalledWith(svg, 1024);
    expect(onChange.mock.calls[0][0]).toBe(png);
  });

  it("does not upload a converted logo when the logo is deleted during the conversion", async () => {
    let finish!: (file: File) => void;

    convert.mockReturnValue(
      new Promise<File>((resolve) => {
        finish = resolve;
      }),
    );
    const onChange = jest.fn();
    const DeleteButton = () => {
      const dispatch = useDispatch();
      const startDelete = () =>
        dispatch({ type: ReduxActionTypes.DELETE_NAVIGATION_LOGO_INIT });

      return <button onClick={startDelete}>Delete</button>;
    };
    const { container, getByText } = render(
      <>
        <ImageInput onChange={onChange} validate={logoImageValidation} />
        <DeleteButton />
      </>,
      // its own store: the delete never ends here
      { initialState: {} },
    );

    fireEvent.change(fileInput(container), { target: { files: [svg] } });
    await waitFor(() => expect(convert).toHaveBeenCalledTimes(1));
    fireEvent.click(getByText("Delete"));
    await act(async () => finish(png));

    expect(onChange).not.toHaveBeenCalled();
  });

  it("shows a toast, keeps the earlier logo visible and clears the input when the conversion fails", async () => {
    convert.mockRejectedValue(new Error("bad"));
    const onChange = jest.fn();
    const { container } = render(
      <ImageInput
        onChange={onChange}
        validate={logoImageValidation}
        value="/api/v1/assets/earlier"
      />,
    );
    const logo = container.querySelector("img") as HTMLImageElement;
    const assigned = watchValue(fileInput(container));

    fireEvent.load(logo);
    fireEvent.change(fileInput(container), { target: { files: [svg] } });

    await waitFor(() => expect(toastShow).toHaveBeenCalledTimes(1));
    expect(toastShow).toHaveBeenCalledWith(
      "This SVG could not be converted to an image. Upload a PNG or JPG instead.",
      { kind: "error" },
    );
    expect(onChange).not.toHaveBeenCalled();
    expect(logo).not.toHaveClass("hidden");
    expect(assigned).toContain("");
  });
});
