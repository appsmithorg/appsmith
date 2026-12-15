import React from "react";
import { fireEvent, render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import AutoToolTipComponent from "./AutoToolTipComponent";
import { ColumnTypes } from "./Constants";

// GHSA-7gw4-4cm3-pxwq: URL cells open only URLs with an allowed scheme.
describe("AutoToolTipComponent URL cell scheme allowlist", () => {
  const mockWindowOpen = jest.fn();
  const originalOpen = window.open;

  beforeAll(() => {
    window.open = mockWindowOpen;
  });

  afterAll(() => {
    window.open = originalOpen;
  });

  beforeEach(() => {
    mockWindowOpen.mockClear();
  });

  function renderUrlCell(title: string) {
    render(
      <AutoToolTipComponent columnType={ColumnTypes.URL} title={title}>
        Cell text
      </AutoToolTipComponent>,
    );
  }

  it.each([
    "custom-app:open",
    "CUSTOM-APP:open",
    " custom-app:open",
    "custom-\tapp:open",
    "other-app:launch",
    "data:text/plain,hello",
    "http://[invalid",
  ])(
    "GHSA-7gw4-4cm3-pxwq: does not open a URL cell that is not an allowed URL (%j)",
    (title) => {
      renderUrlCell(title);

      fireEvent.click(screen.getByText("Cell text"));

      expect(mockWindowOpen).not.toHaveBeenCalled();
    },
  );

  it.each([
    "https://example.com/page",
    "mailto:team@example.com",
    "/relative/page",
  ])("opens a URL cell with an allowed scheme in a new tab (%s)", (title) => {
    renderUrlCell(title);

    fireEvent.click(screen.getByText("Cell text"));

    expect(mockWindowOpen).toHaveBeenCalledWith(
      title,
      "_blank",
      "noopener,noreferrer",
    );
  });
});
