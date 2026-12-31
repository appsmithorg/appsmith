import React from "react";
import { Button, Tooltip } from "@appsmith/ads";
import { useFormatJSObject } from "../../useFormatJSObject";

interface Props {
  disabled: boolean;
  jsCollectionId: string;
}

/**
 * Toolbar button that formats the JS object with Prettier.
 * It formats only the selection when text is selected in the editor.
 */
export const JSFormatCode = ({ disabled, jsCollectionId }: Props) => {
  const { formatCode, isFormatting, label, refreshLabel, shortcutText } =
    useFormatJSObject({ disabled, jsCollectionId, source: "toolbar" });

  return (
    <Tooltip content={`${label} (${shortcutText})`} placement="bottom">
      <Button
        aria-label={label}
        data-testid="t--js-format-code"
        isDisabled={disabled}
        isIconButton
        isLoading={isFormatting}
        kind="tertiary"
        onClick={formatCode}
        onFocus={refreshLabel}
        onMouseEnter={refreshLabel}
        size="md"
        startIcon="code"
      />
    </Tooltip>
  );
};
