import React from "react";
import "@testing-library/jest-dom";
import { act, fireEvent, render, screen } from "@testing-library/react";

import FilePickerV2, { FileType } from "./index";
import type { FileUploader } from "./index";

const PREVIOUS_URL = "https://example.test/previous.png";

const getInput = (container: HTMLElement) =>
  container.querySelector("input[type=file]") as HTMLInputElement;
const getBackground = (container: HTMLElement) =>
  container.querySelector(".upload-form-container") as HTMLElement;
const getForm = (container: HTMLElement) =>
  container.querySelector(".button-wrapper") as HTMLElement;

const pick = (input: HTMLInputElement, file: File) =>
  fireEvent.change(input, { target: { files: [file] } });

describe("FilePickerV2 image upload", () => {
  const originalCreateObjectURL = window.URL.createObjectURL;
  const originalRevokeObjectURL = window.URL.revokeObjectURL;
  const file = new File(["<svg></svg>"], "logo.svg", { type: "image/svg+xml" });

  beforeEach(() => {
    window.URL.createObjectURL = jest.fn(() => "blob:logo");
    window.URL.revokeObjectURL = jest.fn();
  });

  // afterAll: the picker still revokes its preview while each test is cleaned up
  afterAll(() => {
    window.URL.createObjectURL = originalCreateObjectURL;
    window.URL.revokeObjectURL = originalRevokeObjectURL;
  });

  const renderPicker = (url?: string) => {
    const fileUploader: jest.MockedFunction<FileUploader> = jest.fn();
    const utils = render(
      <FilePickerV2
        fileType={FileType.IMAGE}
        fileUploader={fileUploader}
        url={url}
      />,
    );

    return { ...utils, fileUploader };
  };

  it("returns to the empty upload form when an upload fails and no logo was set", () => {
    const { container, fileUploader } = renderPicker();

    pick(getInput(container), file);
    expect(getForm(container).style.display).toBe("none");
    expect(getBackground(container).style.opacity).toBe("0.5");

    const onError = fileUploader.mock.calls[0][3];

    act(() => onError?.());

    expect(getForm(container).style.display).toBe("flex");
    expect(getBackground(container).style.opacity).toBe("1");
    expect(getBackground(container).style.backgroundImage).not.toContain(
      "blob:logo",
    );
  });

  it("shows the previous logo again when an upload fails", () => {
    const { container, fileUploader } = renderPicker(PREVIOUS_URL);

    pick(getInput(container), file);

    const onError = fileUploader.mock.calls[0][3];

    act(() => onError?.());

    expect(getBackground(container).style.backgroundImage).toContain(
      PREVIOUS_URL,
    );
    expect(getBackground(container).style.opacity).toBe("1");
    expect(getForm(container).style.display).toBe("none");
  });

  it("shows the logo saved by an earlier upload when a later upload fails", () => {
    const savedUrl = "https://example.test/saved.png";
    const { container, fileUploader, rerender } = renderPicker(PREVIOUS_URL);

    pick(getInput(container), file);
    pick(getInput(container), file);
    rerender(
      <FilePickerV2
        fileType={FileType.IMAGE}
        fileUploader={fileUploader}
        url={savedUrl}
      />,
    );
    act(() => fileUploader.mock.calls[1][3]?.());

    expect(getBackground(container).style.backgroundImage).toContain(savedUrl);
  });

  it("resets after the progress already reached 100", () => {
    const { container, fileUploader } = renderPicker();

    pick(getInput(container), file);

    const [, setProgress, , onError] = fileUploader.mock.calls[0];

    act(() => setProgress(100));
    act(() => onError?.());

    expect(getForm(container).style.display).toBe("flex");
    expect(getBackground(container).style.backgroundImage).not.toContain(
      "blob:logo",
    );
  });

  it("accepts the same file again after a failure", () => {
    const { container, fileUploader } = renderPicker();
    const input = getInput(container);

    pick(input, file);
    act(() => fileUploader.mock.calls[0][3]?.());

    expect(input.value).toBe("");

    pick(input, file);
    expect(fileUploader).toHaveBeenCalledTimes(2);
  });

  it("stays empty when an upload fails after the logo was removed", () => {
    const { container, fileUploader } = renderPicker(PREVIOUS_URL);

    pick(getInput(container), file);

    const [, setProgress, , onError] = fileUploader.mock.calls[0];

    act(() => setProgress(100));
    fireEvent.click(screen.getByText("Remove"));
    act(() => onError?.());

    expect(getBackground(container).style.backgroundImage).not.toContain(
      PREVIOUS_URL,
    );
    expect(getForm(container).style.display).toBe("flex");
  });

  describe("with prepareFile", () => {
    const svg = new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" });
    const png = new File(["png"], "logo.png", { type: "image/png" });

    const deferred = () => {
      let resolve!: (file: File) => void;
      let reject!: (error: Error) => void;
      const promise = new Promise<File>((res, rej) => {
        resolve = res;
        reject = rej;
      });

      return { promise, resolve, reject };
    };

    const renderPrepared = (
      prepareFile: (file: File) => Promise<File>,
      url?: string,
    ) => {
      const fileUploader: jest.MockedFunction<FileUploader> = jest.fn();
      const onPrepareFileError = jest.fn();
      const utils = render(
        <FilePickerV2
          fileType={FileType.IMAGE}
          fileUploader={fileUploader}
          onPrepareFileError={onPrepareFileError}
          prepareFile={prepareFile}
          url={url}
        />,
      );

      return { ...utils, fileUploader, onPrepareFileError };
    };

    it("shows the uploading state without a picture while preparing, then only the prepared file", async () => {
      const pending = deferred();
      const { container, fileUploader } = renderPrepared(
        async () => pending.promise,
      );

      pick(getInput(container), svg);

      expect(getForm(container).style.display).toBe("none");
      expect(getBackground(container).style.backgroundImage).toBe("");
      expect(window.URL.createObjectURL).not.toHaveBeenCalled();

      await act(async () => {
        pending.resolve(png);
        await pending.promise;
      });

      expect(window.URL.createObjectURL).toHaveBeenCalledTimes(1);
      expect(window.URL.createObjectURL).toHaveBeenCalledWith(png);
      expect(getBackground(container).style.backgroundImage).toContain(
        "blob:logo",
      );
      expect(fileUploader.mock.calls[0][0]).toBe(png);
    });

    it("resets the picker and reports the error when preparing fails", async () => {
      const failing = deferred();
      const { container, fileUploader, onPrepareFileError } = renderPrepared(
        async () => failing.promise,
      );

      pick(getInput(container), svg);
      await act(async () => {
        failing.reject(new Error("bad"));
        await failing.promise.catch(() => undefined);
      });

      expect(onPrepareFileError).toHaveBeenCalledTimes(1);
      expect(fileUploader).not.toHaveBeenCalled();
      expect(getForm(container).style.display).toBe("flex");
      expect(window.URL.createObjectURL).not.toHaveBeenCalled();
    });

    it("lets the last pick win", async () => {
      const first = deferred();
      const second = deferred();
      const pending = [first.promise, second.promise];
      const prepare = async () => pending.shift() as Promise<File>;
      const { container, fileUploader } = renderPrepared(prepare);
      const input = getInput(container);

      pick(input, svg);
      pick(input, svg);
      await act(async () => {
        second.resolve(png);
        await second.promise;
      });
      await act(async () => {
        first.resolve(new File(["1"], "first.png", { type: "image/png" }));
        await first.promise;
      });

      expect(fileUploader).toHaveBeenCalledTimes(1);
      expect(fileUploader.mock.calls[0][0]).toBe(png);
    });

    it("does nothing when unmounted while preparing", async () => {
      const pending = deferred();
      const { container, fileUploader, unmount } = renderPrepared(
        async () => pending.promise,
      );

      pick(getInput(container), svg);
      unmount();
      await act(async () => {
        pending.resolve(png);
        await pending.promise;
      });

      expect(fileUploader).not.toHaveBeenCalled();
      expect(window.URL.createObjectURL).not.toHaveBeenCalled();
    });

    it("drops the pending pick when the logo is removed while preparing", async () => {
      const pending = deferred();
      const { container, fileUploader } = renderPrepared(
        async () => pending.promise,
        PREVIOUS_URL,
      );

      pick(getInput(container), svg);
      fireEvent.click(screen.getByText("Remove"));
      await act(async () => {
        pending.resolve(png);
        await pending.promise;
      });

      expect(fileUploader).not.toHaveBeenCalled();
      expect(getForm(container).style.display).toBe("flex");
    });

    it("revokes the preview URL when the picture is replaced and on unmount", async () => {
      (window.URL.createObjectURL as jest.Mock)
        .mockReturnValueOnce("blob:first")
        .mockReturnValueOnce("blob:second");
      const { container, unmount } = renderPrepared(async (file) => file);
      const input = getInput(container);

      await act(async () => {
        pick(input, png);
      });
      expect(window.URL.revokeObjectURL).not.toHaveBeenCalled();

      await act(async () => {
        pick(input, png);
      });
      expect(window.URL.revokeObjectURL).toHaveBeenCalledWith("blob:first");

      unmount();
      expect(window.URL.revokeObjectURL).toHaveBeenCalledWith("blob:second");
    });
  });
});
