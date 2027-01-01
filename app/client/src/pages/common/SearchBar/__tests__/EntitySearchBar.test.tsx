import React from "react";
import { act, fireEvent, render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import { MemoryRouter } from "react-router-dom";
import { getOrganizationConfig } from "ee/selectors/organizationSelectors";
import { getPackagesList } from "ee/selectors/packageSelectors";
import { searchEntities } from "ee/actions/workspaceActions";
import EntitySearchBar from "../EntitySearchBar";

const SEARCH_DELAY_MS = 1000;
const mockDispatch = jest.fn();
let mockPackages: { id: string; name: string }[] = [];

jest.mock("react-redux", () => ({
  ...jest.requireActual("react-redux"),
  useDispatch: () => mockDispatch,
  useSelector: (selector: unknown) => mockUseSelector(selector),
}));

jest.mock("utils/hooks/useDeviceDetect", () => ({
  useIsMobileDevice: () => false,
}));

jest.mock("pages/Applications/ProductUpdatesModal", () => () => null);
jest.mock("pages/common/SearchBar/HomepageHeaderAction", () => () => null);
jest.mock("pages/common/ProfileDropdown", () => () => null);
jest.mock("pages/common/MobileSidebar", () => () => null);
jest.mock("pages/common/SearchBar/MobileEntitySearchField", () => () => null);

// Shows what the search bar passes to the results list.
jest.mock(
  "pages/common/SearchBar/DesktopEntitySearchField",
  () =>
    ({
      handleSearchInput,
      noSearchResults,
      searchedPackages,
    }: {
      handleSearchInput: (text: string) => void;
      noSearchResults: boolean;
      searchedPackages: { id: string; name: string }[];
    }) => (
      <div>
        <input
          aria-label="search"
          onChange={(event) => handleSearchInput(event.target.value)}
        />
        {noSearchResults && <p>No results</p>}
        <ul>
          {searchedPackages.map(({ id, name }) => (
            <li key={id}>{name}</li>
          ))}
        </ul>
      </div>
    ),
);

function mockUseSelector(selector: unknown) {
  if (selector === getPackagesList) return mockPackages;

  if (selector === getOrganizationConfig) return {};

  return undefined;
}

const searchBar = (
  <MemoryRouter>
    <EntitySearchBar />
  </MemoryRouter>
);

function type(text: string) {
  fireEvent.change(screen.getByLabelText("search"), {
    target: { value: text },
  });
}

function wait(ms: number) {
  act(() => {
    jest.advanceTimersByTime(ms);
  });
}

const shownPackages = () =>
  screen.queryAllByRole("listitem").map((item) => item.textContent);

describe("EntitySearchBar", () => {
  const packages = [
    { id: "1", name: "Billing tools" },
    { id: "2", name: "Warehouse" },
  ];

  beforeEach(() => {
    jest.useFakeTimers();
    mockDispatch.mockClear();
    mockPackages = [];
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("searches a list that loaded after the first render", () => {
    const { rerender } = render(searchBar);

    mockPackages = packages;
    rerender(React.cloneElement(searchBar));
    type("Billing");
    wait(SEARCH_DELAY_MS);

    expect(shownPackages()).toEqual(["Billing tools"]);
    expect(screen.queryByText("No results")).not.toBeInTheDocument();
  });

  it("updates the results when the list loads after the search ran", () => {
    const { rerender } = render(searchBar);

    type("Billing");
    wait(SEARCH_DELAY_MS);
    expect(shownPackages()).toEqual([]);

    mockPackages = packages;
    rerender(React.cloneElement(searchBar));

    expect(shownPackages()).toEqual(["Billing tools"]);
  });

  it("searches once, for the last text, after the delay", () => {
    mockPackages = packages;
    render(searchBar);

    type("Ware");
    wait(SEARCH_DELAY_MS - 1);
    type("Billing");
    wait(SEARCH_DELAY_MS - 1);

    expect(mockDispatch).not.toHaveBeenCalledWith(searchEntities("Ware"));
    expect(shownPackages()).toEqual([]);

    wait(1);

    const searches = mockDispatch.mock.calls.filter(
      ([action]) => action.type === searchEntities("").type,
    );

    expect(searches).toEqual([[searchEntities("Billing")]]);
    expect(shownPackages()).toEqual(["Billing tools"]);
  });
});
