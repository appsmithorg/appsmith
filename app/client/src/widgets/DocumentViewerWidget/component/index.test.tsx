import React from "react";
import { render } from "@testing-library/react";
import DocumentViewerComponent, {
  getDocViewerConfigs,
} from "widgets/DocumentViewerWidget/component";
import { Renderers } from "../constants";

const mockDocumentViewer = jest.fn<null, [unknown]>(() => null);

jest.mock("react-documents", () => ({
  DocumentViewer: (props: unknown) => mockDocumentViewer(props),
}));

describe("validate document viewer url", () => {
  it("validate correct config should return for extension based urls", () => {
    const input = [
      "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.docx",
      "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.odt",
      "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.rtf",
      "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.pdf",
      "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.txt",
    ];

    const expected = [
      {
        url: "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.docx",
        viewer: "office",
        errorMessage: "",
        renderer: Renderers.DOCUMENT_VIEWER,
      },
      {
        url: "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.odt",
        viewer: "url",
        errorMessage: "Current file type is not supported",
        renderer: Renderers.ERROR,
      },
      {
        url: "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.rtf",
        viewer: "url",
        errorMessage: "Current file type is not supported",
        renderer: Renderers.ERROR,
      },
      {
        url: "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.pdf",
        viewer: "url",
        errorMessage: "",
        renderer: Renderers.DOCUMENT_VIEWER,
      },
      {
        url: "https://roteemealplancover.s3.ap-south-1.amazonaws.com/sample/Project+proposal.txt",
        viewer: "url",
        errorMessage: "",
        renderer: Renderers.DOCUMENT_VIEWER,
      },
    ];

    for (let index = 0; index < input.length; index++) {
      const result = getDocViewerConfigs(input[index]);

      expect(result).toStrictEqual(expected[index]);
    }
  });

  it("validate errorMessage should return for empty url", () => {
    const input = "";
    const result = getDocViewerConfigs(input);

    expect(result).toStrictEqual({
      url: "",
      viewer: "url",
      errorMessage: "No document url provided for viewer",
      renderer: Renderers.ERROR,
    });
  });
});

describe("GHSA-q9w9-q42f-6rq7: document URL scheme allowlist", () => {
  beforeEach(() => {
    mockDocumentViewer.mockClear();
  });

  const disallowed = [
    "custom-app:open",
    "CUSTOM-APP:open",
    " custom-app:open",
    "custom-\tapp:open",
    "other-app:launch",
    "data:text/plain,hello",
    "blob:https://example.com/0000",
    "custom-app:dropbox.com",
    "file:///tmp/report.pdf",
  ];

  it.each(disallowed)(
    "GHSA-q9w9-q42f-6rq7: returns the error renderer for a document URL whose scheme is not allowed (%j)",
    (docUrl) => {
      const result = getDocViewerConfigs(docUrl);

      expect(result.renderer).toBe(Renderers.ERROR);
      expect(result.url).toBe("");
      expect(result.errorMessage).toBe(
        "Only http and https document URLs are supported",
      );
    },
  );

  it.each(disallowed)(
    "GHSA-q9w9-q42f-6rq7: does not pass a document URL whose scheme is not allowed to the document frame (%j)",
    (docUrl) => {
      render(<DocumentViewerComponent docUrl={docUrl} />);

      expect(mockDocumentViewer).not.toHaveBeenCalled();
    },
  );

  it("keeps rendering a base64 PDF document", () => {
    const docUrl = "data:application/pdf;base64,JVBERi0xLjIK";

    expect(getDocViewerConfigs(docUrl)).toMatchObject({
      url: docUrl,
      renderer: Renderers.DOCUMENT_VIEWER,
      errorMessage: "",
    });
  });

  it("keeps rendering a base64 PDF document with an uppercase base64 marker", () => {
    expect(
      getDocViewerConfigs("data:application/pdf;BASE64,JVBERi0xLjIK"),
    ).toMatchObject({
      url: "data:application/pdf;base64,JVBERi0xLjIK",
      renderer: Renderers.DOCUMENT_VIEWER,
      errorMessage: "",
    });
  });

  it("keeps rendering a base64 docx document with an uppercase base64 marker", () => {
    const docUrl =
      "data:application/vnd.openxmlformats-officedocument.wordprocessingml.document;Base64,UEsDBA==";

    expect(getDocViewerConfigs(docUrl)).toMatchObject({
      renderer: Renderers.DOCX_VIEWER,
      errorMessage: "",
    });
  });

  it.each([
    "data:text/plain;charset=ascii,hello;base64,AAAA",
    "data:text/plain,hello;BASE64,AAAA",
  ])(
    "GHSA-q9w9-q42f-6rq7: returns the error renderer for data whose base64 marker is not at the end of its media type (%s)",
    (docUrl) => {
      expect(getDocViewerConfigs(docUrl)).toMatchObject({
        url: "",
        renderer: Renderers.ERROR,
      });
    },
  );

  it("GHSA-q9w9-q42f-6rq7: returns the error renderer for base64 data with a second base64 marker", () => {
    expect(
      getDocViewerConfigs("data:application/pdf;base64,JVBERi0x;base64,AAAA"),
    ).toMatchObject({
      renderer: Renderers.ERROR,
    });
  });

  it("keeps rendering a base64 docx document with the docx renderer", () => {
    const docUrl =
      "data:application/vnd.openxmlformats-officedocument.wordprocessingml.document;base64,UEsDBA==";

    expect(getDocViewerConfigs(docUrl)).toMatchObject({
      renderer: Renderers.DOCX_VIEWER,
      errorMessage: "",
    });
  });

  it.each([
    "http://example.com/report.pdf",
    "https://example.com/report.pdf",
    "https://example.com/report",
  ])("passes a web document URL to the document frame (%s)", (docUrl) => {
    render(<DocumentViewerComponent docUrl={docUrl} />);

    expect(mockDocumentViewer).toHaveBeenCalledWith(
      expect.objectContaining({ url: docUrl, viewer: "url" }),
    );
  });
});
