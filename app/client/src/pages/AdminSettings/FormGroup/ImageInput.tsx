import type { WrappedFieldInputProps, WrappedFieldMetaProps } from "redux-form";
import { Field } from "redux-form";
import { Button } from "@appsmith/ads";
import React, { memo, useRef, useState, useEffect } from "react";

import type { FormTextFieldProps } from "components/utils/ReduxFormTextField";

import type { SettingComponentProps } from "./Common";
import { FormGroup } from "./Common";
import { ContentBox } from "../components";
import { getAssetUrl } from "ee/utils/airgapHelpers";
import { useLogoPngConversion } from "utils/hooks/useLogoPngConversion";

/** Largest PNG made from a picked SVG. The same limit as the brand logo. */
const MAX_CONVERTED_PNG_KB = 2048;

interface ImageInputProps {
  /** File types the picker offers, as in the input `accept` attribute. */
  accept?: string;
  // TODO: Fix this the next time the file is edited
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  value?: any;
  // TODO: Fix this the next time the file is edited
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  onChange?(value?: any): void;
  validate?(
    e: React.ChangeEvent<HTMLInputElement>,
    callback?: (e: React.ChangeEvent<HTMLInputElement>) => void,
  ): void;
  className?: string;
  defaultValue?: string;
}
export const ImageInput = (props: ImageInputProps) => {
  const {
    accept = "image/*",
    className,
    defaultValue,
    onChange,
    validate,
    value,
  } = props;
  const [preview, setPreview] = useState<string | ArrayBuffer | null>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const convertToPng = useLogoPngConversion(MAX_CONVERTED_PNG_KB);

  // trigger file input on click of upload logo button
  const onFileInputClick = () => {
    fileInputRef.current?.click();
  };

  // on upload, pass the blob to api
  const onFileInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];

    if (!file) return;

    // validate the file, if invalid, show error
    // else call the callback. An SVG becomes a PNG first: the preview and
    // onChange get the PNG, never the SVG.
    validate &&
      validate(e, () => {
        convertToPng(
          file,
          (logo) => {
            const reader = new FileReader();

            reader.readAsDataURL(logo);

            reader.onloadend = function () {
              setPreview(reader.result);
            };

            onChange && onChange(logo);
          },
          () => {
            // The validator has read the file by now: clear the input so the
            // same file can be picked again.
            if (fileInputRef.current) fileInputRef.current.value = "";
          },
        );
      });
  };

  useEffect(() => {
    setPreview(null);
  }, [defaultValue]);

  return (
    <ContentBox
      className={`relative flex items-center justify-center w-full border h-28 group ${
        className ? className : ""
      }`}
    >
      <img
        alt="Preview"
        className="h-8"
        // TODO: Fix this the next time the file is edited
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        src={getAssetUrl((preview as any) || value)}
      />
      <div className="absolute inset-0 items-center justify-center hidden gap-2 group-hover:flex bg-opacity-20 hover-state">
        <Button onClick={onFileInputClick} size="md" startIcon="upload-line">
          Upload file
        </Button>
      </div>

      <input
        accept={accept}
        className="hidden"
        onChange={onFileInputChange}
        ref={fileInputRef}
        type="file"
      />
    </ContentBox>
  );
};

function FieldImageInput() {
  return function FieldCheckbox(
    componentProps: FormTextFieldProps & {
      meta: Partial<WrappedFieldMetaProps>;
      input: Partial<WrappedFieldInputProps>;
    },
  ) {
    return <ImageInput value={componentProps.input.value} />;
  };
}

export function ImageInputComponent({ setting }: SettingComponentProps) {
  return (
    <FormGroup setting={setting}>
      <Field component={FieldImageInput()} name={setting.name} />
    </FormGroup>
  );
}

export default memo(ImageInputComponent);
