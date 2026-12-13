// SPDX-License-Identifier: AGPL-3.0-only

import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { VirtualList } from "./VirtualList";

it.each([1000, 10000, 100000])("creates only visible and pinned rows out of %i", (count) => {
  const renderRow = vi.fn((index: number) => <span>{index}</span>);
  renderToStaticMarkup(
    <VirtualList
      count={count}
      getItemKey={(index) => "entry-" + index}
      renderRow={renderRow}
      pinned={[count - 1, count - 2, count - 3]}
    />,
  );
  expect(renderRow.mock.calls.length).toBeLessThan(32);
  for (const index of [0, count - 3, count - 2, count - 1])
    expect(renderRow).toHaveBeenCalledWith(index);
});
