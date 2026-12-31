import React, { useCallback, useState } from "react";
import { Flex, Switch, Text } from "@appsmith/ads";
import {
  isFormatOnSaveEnabled,
  setFormatOnSaveEnabled,
} from "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor";
import { getSaveAndAutoIndentKey } from "components/editorComponents/CodeEditor/utils/saveAndAutoIndent";
import { createMessage, JS_EDITOR_FORMAT } from "ee/constants/messages";
import AnalyticsUtil from "ee/utils/AnalyticsUtil";

const DESCRIPTION_ID = "t--js-format-on-save-description";

// Turns a key map name such as "Cmd-S" into the text "Cmd + S".
const getSaveShortcutKeyText = () =>
  getSaveAndAutoIndentKey().split("-").join(" + ");

/**
 * Lets the user turn on "Format on save" for the JS object editor.
 *
 * - The choice is personal and kept in this browser. It applies to all JS
 *   objects, and it stays editable when the user cannot edit the JS object.
 * - Render it only next to a JS object code editor. It has no effect in a
 *   place without one.
 */
export const JSFormatOnSaveSetting = () => {
  const [isEnabled, setIsEnabled] = useState(isFormatOnSaveEnabled);

  const onChange = useCallback((isSelected: boolean) => {
    setFormatOnSaveEnabled(isSelected);
    setIsEnabled(isSelected);

    AnalyticsUtil.logEvent("JS_OBJECT_SETTINGS_CHANGED", {
      toggleSetting: "FORMAT_ON_SAVE",
      toggleValue: isSelected,
    });
  }, []);

  return (
    <Flex flexDirection="column" gap="spaces-2" w="100%">
      <Text kind="heading-xs">
        {createMessage(JS_EDITOR_FORMAT.SETTINGS_TITLE)}
      </Text>
      <Switch
        aria-describedby={DESCRIPTION_ID}
        data-testid="t--js-format-on-save"
        isSelected={isEnabled}
        onChange={onChange}
      >
        {createMessage(JS_EDITOR_FORMAT.FORMAT_ON_SAVE)}
      </Switch>
      <Text
        color="var(--ads-v2-color-fg-muted)"
        id={DESCRIPTION_ID}
        kind="body-s"
      >
        {createMessage(
          JS_EDITOR_FORMAT.FORMAT_ON_SAVE_DESCRIPTION,
          getSaveShortcutKeyText(),
        )}
      </Text>
    </Flex>
  );
};
