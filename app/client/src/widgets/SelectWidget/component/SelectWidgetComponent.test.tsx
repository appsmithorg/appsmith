import React from "react";
import { fireEvent, render, screen } from "@testing-library/react";
import SelectComponent, { type SelectComponentProps } from "./index";

const mockProps: SelectComponentProps = {
  borderRadius: "",
  compactMode: false,
  dropDownWidth: 0,
  height: 0,
  isFilterable: false,
  isLoading: false,
  isValid: false,
  labelText: "",
  onFilterChange: jest.fn(),
  onOptionSelected: jest.fn(),
  onDropdownClose: jest.fn(),
  onDropdownOpen: jest.fn(),
  options: [],
  serverSideFiltering: false,
  width: 0,
  widgetId: "",
};

describe("SelectComponent", () => {
  it("should call onDropdownClose only once when select button is clicked twice", () => {
    render(<SelectComponent {...mockProps} />);
    const dropdownButton = screen.getByTestId("selectbutton.btn.main");

    fireEvent.click(dropdownButton);

    expect(mockProps.onDropdownOpen).toHaveBeenCalledTimes(1);
    fireEvent.click(dropdownButton);

    expect(mockProps.onDropdownClose).toHaveBeenCalledTimes(1);
  });

  it("should not keep focus highlight on the first option when another option is selected or hovered", () => {
    const options = [
      { label: "Blue", value: "BLUE" },
      { label: "Green", value: "GREEN" },
      { label: "Red", value: "RED" },
    ];

    render(
      <SelectComponent
        {...mockProps}
        options={options}
        selectedIndex={1}
        value="GREEN"
      />,
    );

    const dropdownButton = screen.getByTestId("selectbutton.btn.main");

    fireEvent.click(dropdownButton);

    expect(screen.getByText("Blue").closest("a")).not.toHaveClass("has-focus");

    const redOption = screen.getByText("Red").closest("a");

    expect(redOption?.parentElement).not.toBeNull();
    fireEvent.mouseEnter(redOption!.parentElement!);

    expect(screen.getByText("Red").closest("a")).toHaveClass("has-focus");
    expect(screen.getByText("Blue").closest("a")).not.toHaveClass("has-focus");
  });
});
