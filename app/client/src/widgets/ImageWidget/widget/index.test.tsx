import ImageWidget from "./index";
import { getAssetUrl } from "ee/utils/airgapHelpers";

jest.mock("ee/utils/airgapHelpers", () => ({
  ...jest.requireActual("ee/utils/airgapHelpers"),
  getAssetUrl: jest.fn(),
}));

const DEFAULT_IMAGE_URL = "https://assets.appsmith.com/widgets/default.png";
const LOCAL_IMAGE_URL = "http://localhost/default.png";
const mockGetAssetUrl = getAssetUrl as jest.MockedFunction<typeof getAssetUrl>;

type ImageProps = ConstructorParameters<typeof ImageWidget>[0];

function createWidget(image: string, defaultImage: string) {
  return new ImageWidget({
    widgetId: "image-widget",
    image,
    defaultImage,
  } as ImageProps);
}

describe("ImageWidget built-in image resolution", () => {
  beforeEach(() => {
    mockGetAssetUrl.mockReset();
  });

  it("resolves the saved default image locally on airgap without changing widget data", () => {
    mockGetAssetUrl.mockReturnValue(LOCAL_IMAGE_URL);
    const widget = createWidget("", DEFAULT_IMAGE_URL);

    const view = widget.getWidgetView();

    expect(view.props.defaultImageUrl).toBe(LOCAL_IMAGE_URL);
    expect(view.props.imageUrl).toBe("");
    expect(widget.props.defaultImage).toBe(DEFAULT_IMAGE_URL);
  });

  it("resolves the built-in image when it is the primary source, including list data bindings", () => {
    mockGetAssetUrl.mockReturnValue(LOCAL_IMAGE_URL);
    const widget = createWidget(DEFAULT_IMAGE_URL, "");

    const view = widget.getWidgetView();

    expect(view.props.imageUrl).toBe(LOCAL_IMAGE_URL);
    expect(widget.props.image).toBe(DEFAULT_IMAGE_URL);
  });

  it.each([
    "https://images.example.com/custom.png",
    "https://assets.appsmith.com/widgets/custom.png",
    "https://assets.appsmith.com.example.com/widgets/default.png",
    "/custom.png",
    "data:image/png;base64,AA==",
  ])("preserves custom primary and fallback URLs: %s", (src) => {
    const widget = createWidget(src, src);

    const view = widget.getWidgetView();

    expect(view.props.imageUrl).toBe(src);
    expect(view.props.defaultImageUrl).toBe(src);
    expect(mockGetAssetUrl).not.toHaveBeenCalled();
  });

  it("preserves the hosted default on instances without airgap", () => {
    mockGetAssetUrl.mockImplementation((src = "") => src);
    const widget = createWidget(DEFAULT_IMAGE_URL, DEFAULT_IMAGE_URL);

    const view = widget.getWidgetView();

    expect(view.props.imageUrl).toBe(DEFAULT_IMAGE_URL);
    expect(view.props.defaultImageUrl).toBe(DEFAULT_IMAGE_URL);
  });
});
