import { shouldHideConnectDataCTA } from "./PropertyPaneView";

describe("shouldHideConnectDataCTA", () => {
  it("hides the call to action for a module widget type", () => {
    expect(shouldHideConnectDataCTA("MODULE_WIDGET_abc-123")).toBe(true);
  });

  it("hides the call to action for a type in the exclude list", () => {
    expect(shouldHideConnectDataCTA("BUTTON_WIDGET")).toBe(true);
    expect(shouldHideConnectDataCTA("MODULE_CONTAINER_WIDGET")).toBe(true);
  });

  it("shows the call to action for a widget that takes data", () => {
    expect(shouldHideConnectDataCTA("SELECT_WIDGET")).toBe(false);
    expect(shouldHideConnectDataCTA("CHART_WIDGET")).toBe(false);
  });

  it("shows the call to action when the prefix is not at the start", () => {
    expect(shouldHideConnectDataCTA("MY_MODULE_WIDGET_TYPE")).toBe(false);
  });

  it("does not throw when the widget has no type", () => {
    expect(shouldHideConnectDataCTA(undefined as unknown as string)).toBe(
      false,
    );
  });
});
