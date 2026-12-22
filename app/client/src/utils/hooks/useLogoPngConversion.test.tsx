import React from "react";
import ReactDOM from "react-dom";
import { act, renderHook } from "@testing-library/react-hooks";
import { toast } from "@appsmith/ads";

import { convertSvgLogoToPng } from "utils/convertSvgLogoToPng";
import { useLogoPngConversion } from "./useLogoPngConversion";

jest.mock("utils/convertSvgLogoToPng", () => ({
  ...jest.requireActual("utils/convertSvgLogoToPng"),
  convertSvgLogoToPng: jest.fn(),
}));

const convert = convertSvgLogoToPng as jest.Mock;
const svg = (name: string) =>
  new File(["<svg/>"], name, { type: "image/svg+xml" });
const png = (name: string) => new File(["png"], name, { type: "image/png" });

const deferred = () => {
  let resolve!: (file: File) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<File>((res, rej) => {
    resolve = res;
    reject = rej;
  });

  return { promise, resolve, reject };
};

describe("useLogoPngConversion", () => {
  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    convert.mockReset();
    toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
  });

  afterEach(() => {
    toastShow.mockRestore();
  });

  it("hands over the PNG of an SVG, never the SVG", async () => {
    const converted = png("logo.png");

    convert.mockResolvedValue(converted);
    const { result } = renderHook(() => useLogoPngConversion(250));
    const onConverted = jest.fn();

    await act(async () => result.current(svg("logo.svg"), onConverted));

    expect(convert).toHaveBeenCalledWith(expect.any(File), 250);
    expect(onConverted).toHaveBeenCalledTimes(1);
    expect(onConverted.mock.calls[0][0]).toBe(converted);
  });

  it("hands over a file that is not an SVG at once, without converting", () => {
    const { result } = renderHook(() => useLogoPngConversion(250));
    const onConverted = jest.fn();
    const file = png("logo.png");

    result.current(file, onConverted);

    expect(onConverted.mock.calls[0][0]).toBe(file);
    expect(convert).not.toHaveBeenCalled();
  });

  it("shows one toast and calls onFailed when the conversion fails", async () => {
    convert.mockRejectedValue(new Error("bad svg"));
    const { result } = renderHook(() => useLogoPngConversion(250));
    const onConverted = jest.fn();
    const onFailed = jest.fn();

    await act(async () => result.current(svg("a.svg"), onConverted, onFailed));

    expect(onConverted).not.toHaveBeenCalled();
    expect(onFailed).toHaveBeenCalledTimes(1);
    expect(toastShow).toHaveBeenCalledTimes(1);
    expect(toastShow).toHaveBeenCalledWith(
      "This SVG could not be converted to an image. Upload a PNG or JPG instead.",
      { kind: "error" },
    );
  });

  it("lets the last pick win when an older conversion finishes later", async () => {
    const first = deferred();
    const second = deferred();

    convert
      .mockReturnValueOnce(first.promise)
      .mockReturnValueOnce(second.promise);
    const { result } = renderHook(() => useLogoPngConversion(250));
    const onFirst = jest.fn();
    const onSecond = jest.fn();

    result.current(svg("a.svg"), onFirst);
    result.current(svg("b.svg"), onSecond);

    await act(async () => second.resolve(png("b.png")));
    await act(async () => first.resolve(png("a.png")));

    expect(onFirst).not.toHaveBeenCalled();
    expect(onSecond).toHaveBeenCalledTimes(1);
    expect(onSecond.mock.calls[0][0].name).toBe("b.png");
  });

  it("ignores a failure of an older pick", async () => {
    const first = deferred();

    convert.mockReturnValueOnce(first.promise);
    const { result } = renderHook(() => useLogoPngConversion(250));
    const onFailed = jest.fn();
    const onSecond = jest.fn();

    result.current(svg("a.svg"), jest.fn(), onFailed);
    result.current(png("b.png"), onSecond);

    await act(async () => first.reject(new Error("late")));

    expect(onFailed).not.toHaveBeenCalled();
    expect(toastShow).not.toHaveBeenCalled();
    expect(onSecond).toHaveBeenCalledTimes(1);
  });

  it.each([
    [
      "result",
      (pending: ReturnType<typeof deferred>) => pending.resolve(png("a.png")),
    ],
    [
      "failure",
      (pending: ReturnType<typeof deferred>) =>
        pending.reject(new Error("late")),
    ],
  ])(
    "drops the %s of a pick made before a cancel, and accepts a later pick",
    async (_label, settle) => {
      const pending = deferred();

      convert.mockReturnValueOnce(pending.promise);
      const { rerender, result } = renderHook(
        ({ cancel }) => useLogoPngConversion(250, cancel),
        { initialProps: { cancel: false } },
      );
      const onConverted = jest.fn();
      const onFailed = jest.fn();
      const onLater = jest.fn();

      result.current(svg("a.svg"), onConverted, onFailed);
      rerender({ cancel: true });
      rerender({ cancel: false });
      await act(async () => settle(pending));

      expect(onConverted).not.toHaveBeenCalled();
      expect(onFailed).not.toHaveBeenCalled();
      expect(toastShow).not.toHaveBeenCalled();

      result.current(png("b.png"), onLater);
      expect(onLater).toHaveBeenCalledTimes(1);
    },
  );

  // Renders without act, which would run the late effects at once.
  it.each([
    [
      "render that cancels",
      (container: HTMLElement, picker: React.ReactElement) => {
        ReactDOM.render(picker, container);
      },
    ],
    [
      "unmount",
      (container: HTMLElement) => {
        ReactDOM.unmountComponentAtNode(container);
      },
    ],
  ])("drops a result that arrives right after the %s", async (_label, stop) => {
    const pending = deferred();

    convert.mockReturnValueOnce(pending.promise);
    let pick!: ReturnType<typeof useLogoPngConversion>;
    const Picker = ({ cancel }: { cancel: boolean }) => {
      pick = useLogoPngConversion(250, cancel);

      return null;
    };
    const container = document.createElement("div");
    const onConverted = jest.fn();

    ReactDOM.render(<Picker cancel={false} />, container);
    pick(svg("a.svg"), onConverted);
    stop(container, <Picker cancel />);
    pending.resolve(png("a.png"));
    await pending.promise;
    await Promise.resolve();

    expect(onConverted).not.toHaveBeenCalled();
    ReactDOM.unmountComponentAtNode(container);
  });

  it("does nothing when unmounted during the conversion", async () => {
    const pending = deferred();

    convert.mockReturnValueOnce(pending.promise);
    const { result, unmount } = renderHook(() => useLogoPngConversion(250));
    const onConverted = jest.fn();

    result.current(svg("a.svg"), onConverted);
    unmount();
    await act(async () => pending.resolve(png("a.png")));

    expect(onConverted).not.toHaveBeenCalled();
  });

  it("does nothing on a failure after unmount", async () => {
    const pending = deferred();

    convert.mockReturnValueOnce(pending.promise);
    const { result, unmount } = renderHook(() => useLogoPngConversion(250));
    const onFailed = jest.fn();

    result.current(svg("a.svg"), jest.fn(), onFailed);
    unmount();
    await act(async () => pending.reject(new Error("late")));

    expect(onFailed).not.toHaveBeenCalled();
    expect(toastShow).not.toHaveBeenCalled();
  });
});
