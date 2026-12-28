import type { DefaultRootState } from "react-redux";
import { LayoutSystemTypes } from "layoutSystems/types";
import { selectFeatureFlagCheck } from "ee/selectors/featureFlagsSelectors";
import { getPersistedPositioningType } from "ee/selectors/layoutPositioningSelectors";
import { getLayoutSystemType } from "./layoutSystemSelectors";

jest.mock("ee/selectors/featureFlagsSelectors", () => ({
  selectFeatureFlagCheck: jest.fn(),
}));

jest.mock("ee/selectors/layoutPositioningSelectors", () => ({
  getPersistedPositioningType: jest.fn(),
}));

const state = {} as DefaultRootState;

const mockPersistedType = (type?: LayoutSystemTypes) =>
  (getPersistedPositioningType as jest.Mock).mockReturnValue(type);

const mockFlags = (enabled: boolean) =>
  (selectFeatureFlagCheck as jest.Mock).mockReturnValue(enabled);

describe("getLayoutSystemType", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    mockFlags(false);
  });

  it("returns FIXED when there is no saved positioning type", () => {
    mockPersistedType(undefined);

    expect(getLayoutSystemType(state)).toBe(LayoutSystemTypes.FIXED);
  });

  it("returns the saved positioning type read through the ee selector", () => {
    mockPersistedType(LayoutSystemTypes.AUTO);

    expect(getLayoutSystemType(state)).toBe(LayoutSystemTypes.AUTO);
    expect(getPersistedPositioningType).toHaveBeenCalledWith(state);
  });

  it("returns FIXED for a saved ANVIL type when no enabling flag is on", () => {
    mockPersistedType(LayoutSystemTypes.ANVIL);

    expect(getLayoutSystemType(state)).toBe(LayoutSystemTypes.FIXED);
  });

  it("returns ANVIL for a saved ANVIL type when an enabling flag is on", () => {
    mockPersistedType(LayoutSystemTypes.ANVIL);
    mockFlags(true);

    expect(getLayoutSystemType(state)).toBe(LayoutSystemTypes.ANVIL);
  });
});
