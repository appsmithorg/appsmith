import { NAVIGATION_SETTINGS } from "constants/AppConstants";
import type React from "react";
import { toast } from "@appsmith/ads";
import {
  getLogoConfigurationSwitches,
  getNextLogoConfiguration,
  logoImageValidation,
} from "./utils";

const { LOGO_CONFIGURATION } = NAVIGATION_SETTINGS;

describe("getLogoConfigurationSwitches", () => {
  it.each([
    [
      LOGO_CONFIGURATION.LOGO_AND_APPLICATION_TITLE,
      { logo: true, applicationTitle: true },
    ],
    [LOGO_CONFIGURATION.LOGO_ONLY, { logo: true, applicationTitle: false }],
    [
      LOGO_CONFIGURATION.APPLICATION_TITLE_ONLY,
      { logo: false, applicationTitle: true },
    ],
    [
      LOGO_CONFIGURATION.NO_LOGO_OR_APPLICATION_TITLE,
      { logo: false, applicationTitle: false },
    ],
  ] as const)(
    "maps %s to the expected switches",
    (logoConfiguration, expected) => {
      expect(getLogoConfigurationSwitches(logoConfiguration)).toEqual(expected);
    },
  );

  it("defaults both switches off for unknown or missing values", () => {
    expect(getLogoConfigurationSwitches(undefined)).toEqual({
      logo: false,
      applicationTitle: false,
    });
  });
});

describe("getNextLogoConfiguration", () => {
  it("turns application title off from logoAndApplicationTitle", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.LOGO_AND_APPLICATION_TITLE,
        "applicationTitle",
      ),
    ).toBe(LOGO_CONFIGURATION.LOGO_ONLY);
  });

  it("turns logo off from logoAndApplicationTitle", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.LOGO_AND_APPLICATION_TITLE,
        "logo",
      ),
    ).toBe(LOGO_CONFIGURATION.APPLICATION_TITLE_ONLY);
  });

  it("turns application title on from logoOnly", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.LOGO_ONLY,
        "applicationTitle",
      ),
    ).toBe(LOGO_CONFIGURATION.LOGO_AND_APPLICATION_TITLE);
  });

  it("turns logo on from applicationTitleOnly", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.APPLICATION_TITLE_ONLY,
        "logo",
      ),
    ).toBe(LOGO_CONFIGURATION.LOGO_AND_APPLICATION_TITLE);
  });

  it("turns both off from applicationTitleOnly by clearing the title", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.APPLICATION_TITLE_ONLY,
        "applicationTitle",
      ),
    ).toBe(LOGO_CONFIGURATION.NO_LOGO_OR_APPLICATION_TITLE);
  });

  it("turns both on from noLogoOrApplicationTitle by enabling the title", () => {
    expect(
      getNextLogoConfiguration(
        LOGO_CONFIGURATION.NO_LOGO_OR_APPLICATION_TITLE,
        "applicationTitle",
      ),
    ).toBe(LOGO_CONFIGURATION.APPLICATION_TITLE_ONLY);
  });
});

describe("logoImageValidation", () => {
  const changeEventFor = (file: File) =>
    ({
      target: { files: [file] },
    }) as unknown as React.ChangeEvent<HTMLInputElement>;

  let toastShow: jest.SpyInstance;

  beforeEach(() => {
    toastShow = jest.spyOn(toast, "show").mockImplementation(jest.fn());
  });

  afterEach(() => {
    toastShow.mockRestore();
  });

  it("calls the callback for an SVG file and shows no toast", () => {
    const callback = jest.fn();
    const event = changeEventFor(
      new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" }),
    );

    logoImageValidation(event, callback);

    expect(callback).toHaveBeenCalledWith(event);
    expect(toastShow).not.toHaveBeenCalled();
  });

  it("rejects a GIF file with the format message", () => {
    const callback = jest.fn();
    const event = changeEventFor(
      new File(["gif"], "logo.gif", { type: "image/gif" }),
    );

    expect(logoImageValidation(event, callback)).toBe(false);
    expect(callback).not.toHaveBeenCalled();
    expect(toastShow).toHaveBeenCalledWith(
      "Uploaded file must be in .PNG, .JPG or .SVG formats.",
      { kind: "error" },
    );
  });
});
