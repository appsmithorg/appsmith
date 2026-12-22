import React from "react";
import "@testing-library/jest-dom";
import { fireEvent, render, screen } from "test/testUtils";
import {
  isFormatOnSaveEnabled,
  setFormatOnSaveEnabled,
} from "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor";
import { LOCAL_STORAGE_KEYS } from "utils/localStorage";
import { JSFormatOnSaveSetting } from "./JSFormatOnSaveSetting";

describe("JSFormatOnSaveSetting", () => {
  beforeEach(() => {
    localStorage.removeItem(LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE);
  });

  it("is off until the user turns it on", () => {
    render(<JSFormatOnSaveSetting />);

    const toggle = screen.getByRole("switch", { name: "Format on save" });

    expect(toggle).not.toBeChecked();
    expect(isFormatOnSaveEnabled()).toBe(false);

    fireEvent.click(toggle);

    expect(toggle).toBeChecked();
    expect(isFormatOnSaveEnabled()).toBe(true);

    fireEvent.click(toggle);

    expect(toggle).not.toBeChecked();
    expect(isFormatOnSaveEnabled()).toBe(false);
  });

  it("shows the choice the user made earlier", () => {
    setFormatOnSaveEnabled(true);

    render(<JSFormatOnSaveSetting />);

    expect(screen.getByTestId("t--js-format-on-save")).toBeChecked();
  });

  it("says where the setting applies", () => {
    render(<JSFormatOnSaveSetting />);

    const toggle = screen.getByRole("switch", { name: "Format on save" });
    const description = screen.getByText(
      /Applies to all JS objects, in this browser only\./,
    );

    // A screen reader reads the description with the switch.
    expect(toggle).toHaveAttribute("aria-describedby", description.id);
    expect(description.id).not.toBe("");
  });
});
