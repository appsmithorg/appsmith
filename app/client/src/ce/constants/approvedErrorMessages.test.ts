import { getSafeErrorMessage } from "ee/constants/approvedErrorMessages";

describe("getSafeErrorMessage", () => {
  it("shows the server's reason when an SSO sign-in is not linked to an existing account", () => {
    // The text of AppsmithError.SSO_ACCOUNT_LINK_REFUSED, as the server sends it.
    const reason =
      "An account with this email already exists. Sign in the way you usually do, or ask your administrator to allow this sign-in method for existing accounts.";

    expect(getSafeErrorMessage(reason)).toBe(reason);
  });
});
