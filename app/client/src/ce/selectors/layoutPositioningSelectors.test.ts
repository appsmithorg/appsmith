import type { DefaultRootState } from "react-redux";
import { getPersistedPositioningType } from "./layoutPositioningSelectors";

const buildState = (currentApplication?: unknown) =>
  ({
    ui: {
      applications: {
        currentApplication,
      },
    },
  }) as unknown as DefaultRootState;

describe("getPersistedPositioningType", () => {
  it("returns the type when the application has one", () => {
    const state = buildState({
      applicationDetail: {
        appPositioning: {
          type: "AUTO",
        },
      },
    });

    expect(getPersistedPositioningType(state)).toBe("AUTO");
  });

  it("returns undefined when there is no current application", () => {
    const state = buildState(undefined);

    expect(getPersistedPositioningType(state)).toBeUndefined();
  });

  it("returns undefined when the application has no applicationDetail", () => {
    const state = buildState({ id: "app-1" });

    expect(getPersistedPositioningType(state)).toBeUndefined();
  });
});
