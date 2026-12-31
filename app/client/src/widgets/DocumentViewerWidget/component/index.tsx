import React, { Suspense, lazy } from "react";
import styled from "styled-components";
import { DocumentViewer } from "react-documents";
import { includes, replace, split, get } from "lodash";
import type { Renderer, ViewerType } from "../constants";
import {
  ALLOWED_DOCUMENT_PROTOCOLS,
  SUPPORTED_EXTENSIONS,
  Renderers,
} from "../constants";
import { hasAllowedURLProtocol, parseURL } from "utils/URLUtils";
import { retryPromise } from "utils/AppsmithUtils";
import Skeleton from "components/utils/Skeleton";

const DocViewer = lazy(async () =>
  retryPromise(async () => import("./DocViewer")),
);
const XlsxViewer = lazy(async () =>
  retryPromise(async () => import("./XlsxViewer")),
);

const ErrorWrapper = styled.div`
  display: flex;
  justify-content: center;
  align-items: center;
  background: #fff;
`;

const checkUrlExtension = (docUrl: string) => {
  // Remove everything to the last slash in URL
  let url = docUrl.slice(1 + docUrl.lastIndexOf("/"));

  // Break URL at ? and take first part (file name, extension)
  url = url.split("?")[0];
  // Sometimes URL doesn't have ? but #, so we should aslo do the same for #
  url = url.split("#")[0];
  // Now we have only filename and extension
  const chunkList = url.split(".");

  if (chunkList.length > 1) {
    const ext = chunkList[chunkList.length - 1];
    // check extension is valid or not
    const validExtension = SUPPORTED_EXTENSIONS.includes(ext);

    return {
      hasExtension: true,
      validExtension: validExtension,
      extension: ext,
    };
  } else {
    // might be preview url
    return { hasExtension: false };
  }
};

const getBlob = (docUrl: string) => {
  // Split into two parts
  const parts = docUrl.split(";base64,");

  // A second marker would leave part of the data undecoded.
  if (parts.length !== 2) {
    return;
  }

  // Hold the content type
  const mimeType = parts[0].split(":")[1];

  try {
    // Decode Base64 string
    const decodedData = window.atob(parts[1]);
    // Create UNIT8ARRAY of size same as row data length
    const uInt8Array = new Uint8Array(decodedData.length);

    // Insert all character code into uInt8Array
    for (let i = 0; i < decodedData.length; ++i) {
      uInt8Array[i] = decodedData.charCodeAt(i);
    }

    // Return BLOB image after conversion
    const blob = new Blob([uInt8Array], { type: mimeType });

    return blob;
  } catch (error) {
    return;
  }
};

// get extension from base64
const getFileExtensionFromBase64 = (docUrl: string) => {
  let extension = "";
  const fileType = docUrl.split(";")[0].split("/")[1];

  switch (fileType) {
    case "vnd.openxmlformats-officedocument.wordprocessingml.document":
      extension = "docx";
      break;
    case "vnd.openxmlformats-officedocument.spreadsheetml.sheet":
      extension = "xlsx";
      break;
    case "vnd.ms-excel":
      extension = "xls";
      break;
    case "plain":
      extension = "txt";
      break;
    case "pdf":
      extension = "pdf";
      break;
    default:
      break;
  }

  return extension;
};

// The base64 marker ends the media type of a data URL, before the first comma.
// It is case-insensitive.
const BASE64_MARKER = /^([^,]*);base64,/i;

// The document frame loads the URL, so only web URLs and base64 data reach it.
// The frame gives base64 data its own origin. Returns the value to use, with a
// lowercase base64 marker, or null when the value is not allowed.
const getAllowedDocumentURL = (docUrl: string): string | null => {
  const parsedUrl = parseURL(docUrl);

  if (!parsedUrl) {
    return null;
  }

  if (parsedUrl.protocol === "data:") {
    return BASE64_MARKER.test(docUrl)
      ? docUrl.replace(BASE64_MARKER, "$1;base64,")
      : null;
  }

  return hasAllowedURLProtocol(parsedUrl, ALLOWED_DOCUMENT_PROTOCOLS)
    ? docUrl
    : null;
};

interface ConfigResponse {
  url: string;
  blob?: Blob;
  viewer: ViewerType;
  renderer: Renderer;
  errorMessage?: string;
}

export const getDocViewerConfigs = (value: string): ConfigResponse => {
  /**
   * From user provided document url decide on which viewer to use
   * handle different cases for url hosts
   * Case 1: Dropbox
   *  if user exported download url than change that to raw url
   * Case 2: Onedrive
   *  change url to embeded url to show in viewer
   * Case 3:
   *  All other urls will be either Google Preview or urls with file extentions ( e.x. from aws s3 )
   *  need to verify urls with extention and use default viewer "url viewer" for them
   */
  let viewer = "url" as ViewerType;
  const allowedDocUrl = value ? getAllowedDocumentURL(value) : value;

  if (allowedDocUrl === null) {
    return {
      url: "",
      viewer,
      errorMessage: "Only http and https document URLs are supported",
      renderer: Renderers.ERROR,
    };
  }

  const docUrl = allowedDocUrl;
  let url = docUrl;
  let blob;
  let errorMessage = !!docUrl ? "" : "No document url provided for viewer";
  let renderer: Renderer = errorMessage
    ? Renderers.ERROR
    : Renderers.DOCUMENT_VIEWER;

  if (docUrl && includes(docUrl, "base64")) {
    const extension = getFileExtensionFromBase64(docUrl);
    const isValidExtension = SUPPORTED_EXTENSIONS.includes(extension);

    if (isValidExtension) {
      blob = getBlob(docUrl);

      if (blob) {
        if (extension === "docx") {
          renderer = Renderers.DOCX_VIEWER;
        } else if (extension === "xlsx" || extension == "xls") {
          renderer = Renderers.XLSX_VIEWER;
        }
      } else {
        errorMessage = "invalid base64 data";
        renderer = Renderers.ERROR;
      }
    } else {
      errorMessage = "Current file type is not supported " + extension;
      renderer = Renderers.ERROR;
    }

    return { blob, url, viewer, errorMessage, renderer };
  }

  // handled dropbox url
  if (includes(url, "dropbox.com")) {
    if (includes(url, "?dl=0") || !includes(url, "?raw=1")) {
      url = replace(url, "?dl=0", "");
      url = url + "?raw=1";
    }

    return { url, viewer, renderer };
  }

  // handled onedrive url
  if (includes(url, "onedrive.live.com")) {
    const onedriveUrl = new URL(url);
    const onedriveUrlParamList = split(onedriveUrl.search, /[?&=]+/);
    const cid = get(
      onedriveUrlParamList,
      onedriveUrlParamList.indexOf("cid") + 1,
    );
    const resid = get(
      onedriveUrlParamList,
      onedriveUrlParamList.indexOf("id") + 1,
    );

    url = `https://onedrive.live.com/embed?cid=${cid}&resid=${resid}&em=2`;

    return { url, viewer, renderer };
  }

  // check url extension and if it is supported
  const { extension, hasExtension, validExtension } = checkUrlExtension(url);

  if (hasExtension) {
    if (validExtension) {
      if (!(extension === "txt" || extension === "pdf")) {
        viewer = "office";
        renderer = Renderers.DOCUMENT_VIEWER;
      }
    } else {
      errorMessage = "Current file type is not supported";
      renderer = Renderers.ERROR;
    }
  }

  return { url, viewer, errorMessage, renderer };
};

function DocumentViewerComponent(props: DocumentViewerComponentProps) {
  const { blob, errorMessage, renderer, url, viewer } = React.useMemo(
    () => getDocViewerConfigs(props.docUrl),
    [props.docUrl],
  );

  switch (renderer) {
    case Renderers.ERROR:
      return <ErrorWrapper>{errorMessage}</ErrorWrapper>;
    case Renderers.DOCX_VIEWER:
      return (
        <Suspense fallback={<Skeleton />}>
          <DocViewer blob={blob} />
        </Suspense>
      );
    case Renderers.XLSX_VIEWER:
      return (
        <Suspense fallback={<Skeleton />}>
          <XlsxViewer blob={blob} />
        </Suspense>
      );
    case Renderers.DOCUMENT_VIEWER:
      return <DocumentViewer url={url} viewer={viewer} />;

    default:
      return null;
  }
}

export interface DocumentViewerComponentProps {
  docUrl: string;
}

export default DocumentViewerComponent;
