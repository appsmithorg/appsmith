import { useCallback, useLayoutEffect, useRef } from "react";
import { toast } from "@appsmith/ads";

import {
  createMessage,
  LOGO_SVG_CONVERSION_ERROR,
} from "ee/constants/messages";
import { convertSvgLogoToPng, SVG_MIME_TYPE } from "utils/convertSvgLogoToPng";

/**
 * Converts a picked SVG logo to PNG and hands the result to `onConverted`.
 * A file that is not an SVG is handed over at once. The last pick wins: the
 * result of an older pick is dropped. Nothing is called after unmount. When
 * `cancelPending` becomes true, the pick that is still converting is dropped.
 * A failed conversion shows one toast and calls `onFailed`.
 */
export const useLogoPngConversion = (
  maxSizeKB: number,
  cancelPending = false,
) => {
  const latestPick = useRef(0);

  // layout effects: no result can arrive between the commit and the cancel
  useLayoutEffect(function cancelPendingPickOnUnmount() {
    return () => {
      latestPick.current += 1;
    };
  }, []);

  useLayoutEffect(
    function cancelPendingPickOnRequest() {
      if (cancelPending) latestPick.current += 1;
    },
    [cancelPending],
  );

  return useCallback(
    (file: File, onConverted: (file: File) => void, onFailed?: () => void) => {
      latestPick.current += 1;

      const pick = latestPick.current;

      if (file.type !== SVG_MIME_TYPE) {
        onConverted(file);

        return;
      }

      convertSvgLogoToPng(file, maxSizeKB).then(
        (png) => {
          if (pick === latestPick.current) onConverted(png);
        },
        () => {
          if (pick !== latestPick.current) return;

          toast.show(createMessage(LOGO_SVG_CONVERSION_ERROR), {
            kind: "error",
          });
          onFailed?.();
        },
      );
    },
    [maxSizeKB],
  );
};
