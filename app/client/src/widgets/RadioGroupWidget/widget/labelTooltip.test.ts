import RadioGroupWidget from "./index";

it("prompts for tooltip text without suggesting a minimum length", () => {
  const general = RadioGroupWidget.getPropertyPaneContentConfig().find(
    (section) => section.sectionName === "General",
  );
  const tooltip = general?.children.find(
    (field) => field.propertyName === "labelTooltip",
  );

  expect(tooltip).toMatchObject({ placeholderText: "Enter tooltip text" });
});
