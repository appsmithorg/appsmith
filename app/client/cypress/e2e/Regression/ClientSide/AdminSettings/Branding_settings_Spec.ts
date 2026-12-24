import {
  agHelper,
  adminSettings,
  locators,
} from "../../../../support/Objects/ObjectsCore";
import AdminsSettings from "../../../../locators/AdminsSettings";

describe(
  "Admin Branding Page - Branding page validations",
  { tags: ["@tag.Settings"] },
  () => {
    it("1. Verify branding data update for community user", () => {
      adminSettings.NavigateToAdminSettings();
      agHelper.AssertElementVisibility(AdminsSettings.LeftPaneBrandingLink);
      agHelper.GetNClick(AdminsSettings.LeftPaneBrandingLink);

      // branding logo PNG
      cy.get(AdminsSettings.AdmingSettingsLogoInput).selectFile(
        "cypress/fixtures/appsmithlogo.png",
        { force: true },
      );
      agHelper.AssertElementAbsence(locators._toastMsg);
      agHelper.AssertElementVisibility(
        AdminsSettings.AdmingSettingsLogoInputImage,
      );
      agHelper.WaitForCondition(() => {
        cy.get(AdminsSettings.BrandingLogo)
          .invoke("attr", "src")
          .then((src) => {
            cy.get(AdminsSettings.AdmingSettingsLogoInputImage)
              .invoke("attr", "src")
              .should("equal", src);
          });
      });

      // branding logo jpg
      cy.get(AdminsSettings.AdmingSettingsLogoInput).selectFile(
        "cypress/fixtures/AAAFlowerVase.jpeg",
        { force: true },
      );
      agHelper.AssertElementAbsence(locators._toastMsg);
      agHelper.AssertElementVisibility(
        AdminsSettings.AdmingSettingsLogoInputImage,
      );
      agHelper.WaitForCondition(() => {
        cy.get(AdminsSettings.BrandingLogo)
          .invoke("attr", "src")
          .then((src) => {
            cy.get(AdminsSettings.AdmingSettingsLogoInputImage)
              .invoke("attr", "src")
              .should("equal", src);
          });
      });

      // branding logo svg
      cy.get(AdminsSettings.AdmingSettingsLogoInput).selectFile(
        "cypress/fixtures/appsmith-community-logo.svg",
        { force: true },
      );

      // an SVG is converted in the browser: the preview is a PNG
      cy.get(AdminsSettings.AdmingSettingsLogoInputImage)
        .should("have.attr", "src")
        .and("match", /^data:image\/png/);
      // no conversion error toast
      agHelper.AssertElementAbsence(locators._toastMsg);
      agHelper.WaitForCondition(() => {
        cy.get(AdminsSettings.BrandingLogo)
          .invoke("attr", "src")
          .then((src) => {
            cy.get(AdminsSettings.AdmingSettingsLogoInputImage)
              .invoke("attr", "src")
              .should("equal", src);
          });
      });

      // an SVG sized in em, without a viewBox: the drawing fills the PNG
      cy.get(AdminsSettings.AdmingSettingsLogoInput).selectFile(
        {
          contents: Cypress.Buffer.from(
            '<svg xmlns="http://www.w3.org/2000/svg" width="2em" height="2em"><rect width="32" height="32" fill="#0000ff"/></svg>',
          ),
          fileName: "em-logo.svg",
          mimeType: "image/svg+xml",
        },
        { force: true },
      );
      cy.get(AdminsSettings.AdmingSettingsLogoInputImage).should(($image) => {
        const image = $image[0] as HTMLImageElement;

        expect(image.src).to.match(/^data:image\/png/);
        expect([image.naturalWidth, image.naturalHeight]).to.deep.equal([
          1024, 1024,
        ]);

        const canvas = document.createElement("canvas");

        canvas.width = image.naturalWidth;
        canvas.height = image.naturalHeight;

        const context = canvas.getContext("2d") as CanvasRenderingContext2D;

        context.drawImage(image, 0, 0);
        expect([...context.getImageData(1000, 1000, 1, 1).data]).to.deep.equal([
          0, 0, 255, 255,
        ]);
      });
      agHelper.AssertElementAbsence(locators._toastMsg);

      // branding favicon png
      cy.get(AdminsSettings.AdmingSettingsFaviconInput).selectFile(
        "cypress/fixtures/branding_sample.png",
        { force: true },
      );
      agHelper.AssertElementAbsence(locators._toastMsg);
      agHelper.AssertElementVisibility(
        AdminsSettings.AdmingSettingsFaviconInputImage,
      );
      cy.get(AdminsSettings.BrandingFavicon)
        .invoke("attr", "src")
        .then((src) => {
          cy.get(AdminsSettings.AdmingSettingsFaviconInputImage)
            .invoke("attr", "src")
            .should("equal", src);
        });

      // branding favicon jpg
      cy.get(AdminsSettings.AdmingSettingsFaviconInput).selectFile(
        "cypress/fixtures/branding_samplejpg.jpg",
        { force: true },
      );
      agHelper.AssertElementAbsence(locators._toastMsg);

      // branding favicon ico
      cy.get(AdminsSettings.AdmingSettingsFaviconInput).selectFile(
        "cypress/fixtures/branding_sampleICO.ico",
        { force: true },
      );
      agHelper.AssertElementAbsence(locators._toastMsg);
    });
  },
);
