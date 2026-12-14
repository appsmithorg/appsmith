import {
  adminSettings,
  agHelper,
} from "../../../../support/Objects/ObjectsCore";
import AdminsSettings from "../../../../locators/AdminsSettings";
import loginPage from "../../../../locators/LoginPage.json";
import {
  ACCOUNT_RECOVERY,
  createMessage,
  RESET_PASSWORD_RESET_SUCCESS,
} from "../../../../../src/ce/constants/messages";

const NEW_PASSWORD = "Recovered-Passw0rd!42";
const LOGIN_ERROR_QUERY = "error=true";

describe(
  "Admin Settings - Account recovery",
  { tags: ["@tag.Settings", "@tag.Authentication"] },
  () => {
    let accountEmail: string;

    // Posts the login form and yields where the server redirects to. A failed
    // login redirects to the login page with `error=true`.
    function baseUrl(): string {
      return Cypress.config().baseUrl || "";
    }

    function loginRedirect(email: string, password: string) {
      const origin = new URL(baseUrl()).origin;

      cy.clearCookie("SESSION");
      cy.clearCookie("XSRF-TOKEN");

      return cy
        .request({
          method: "POST",
          url: "api/v1/login",
          headers: { origin, "X-Requested-By": "Appsmith" },
          followRedirect: false,
          form: true,
          body: { username: email, password },
        })
        .then((response) => {
          expect(response.status).to.equal(302);

          return cy.wrap(String(response.headers.location));
        });
    }

    before(() => {
      cy.generateUUID().then((uid) => {
        accountEmail = `${uid}@appsmith.com`;

        return cy.SignupFromAPI(accountEmail, Cypress.env("PASSWORD"));
      });
    });

    it("1. An instance administrator generates a link and the person sets a new password with it", () => {
      // Pre-state: the old password works and the new one does not.
      loginRedirect(accountEmail, Cypress.env("PASSWORD")).then((location) => {
        expect(location).to.not.include(LOGIN_ERROR_QUERY);
      });
      loginRedirect(accountEmail, NEW_PASSWORD).then((location) => {
        expect(location).to.include(LOGIN_ERROR_QUERY);
      });

      cy.LoginFromAPI(Cypress.env("USERNAME"), Cypress.env("PASSWORD"));
      // The Cypress proxy drops the Origin header of this request, and the
      // route needs it. A browser always sends it. So the test puts it back.
      cy.intercept(
        { method: "POST", url: "**/api/v1/admin/account-recovery/links" },
        (req) => {
          req.headers["Origin"] = new URL(baseUrl()).origin;
          req.continue();
        },
      ).as("generateLink");

      adminSettings.NavigateToAdminSettings();
      agHelper.GetNClick(AdminsSettings.accountRecoveryTab);
      agHelper.GetNClick(AdminsSettings.accountRecoveryOpen);
      agHelper.AssertElementVisibility(AdminsSettings.accountRecoveryModal);
      cy.get(AdminsSettings.accountRecoverySubmit).should("be.disabled");

      cy.get(AdminsSettings.accountRecoveryEmail).type(accountEmail);
      cy.get(AdminsSettings.accountRecoveryPassword).type(
        Cypress.env("PASSWORD"),
        { log: false },
      );
      cy.get(AdminsSettings.accountRecoverySubmit).should("be.enabled").click();

      cy.wait("@generateLink").then((interception) => {
        // Only the key names are asserted. A failed assertion on the body
        // would print the administrator's password.
        expect(Object.keys(interception.request.body).sort()).to.deep.equal([
          "currentPassword",
          "email",
        ]);
        expect(interception.request.body.email).to.equal(accountEmail);
        expect(interception.response?.statusCode).to.equal(200);
        expect(interception.response?.body.responseMeta.success).to.equal(true);
        expect(interception.response?.body.data.type).to.equal("RECOVERY");
      });

      cy.get(AdminsSettings.accountRecoveryResult).should(
        "contain.text",
        createMessage(ACCOUNT_RECOVERY.resultRecovery, accountEmail),
      );

      cy.get(AdminsSettings.accountRecoveryLink)
        .invoke("val")
        .then((value) => {
          const link = new URL(String(value));

          // The server builds the link from the address the instance is
          // configured with. It must be the address under test.
          expect(link.origin).to.equal(new URL(baseUrl()).origin);

          agHelper.GetNClick(AdminsSettings.accountRecoveryDone);
          cy.get(AdminsSettings.accountRecoveryModal).should("not.exist");

          // The person who gets the link is not signed in.
          cy.LogOut(false);
          // Visit the path on the test base URL, whatever host the link has.
          return cy.visit(link.pathname + link.search, { timeout: 60000 });
        });

      cy.get(loginPage.password).should("be.visible").type(NEW_PASSWORD, {
        log: false,
      });
      cy.get(loginPage.submitBtn).click();
      cy.contains(createMessage(RESET_PASSWORD_RESET_SUCCESS)).should(
        "be.visible",
      );

      // Post-state: the old password no longer works and the new one does.
      loginRedirect(accountEmail, Cypress.env("PASSWORD")).then((location) => {
        expect(location).to.include(LOGIN_ERROR_QUERY);
      });
      loginRedirect(accountEmail, NEW_PASSWORD).then((location) => {
        expect(location).to.not.include(LOGIN_ERROR_QUERY);
      });
    });

    // The created account is not deleted. The only delete-user helper,
    // `cy.DeleteUser`, drives the EE users page, and this spec also runs on CE.
  },
);
