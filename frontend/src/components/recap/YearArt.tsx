// SPDX-License-Identifier: AGPL-3.0-only

import { useId } from "react";

// One folded contour, repeated at different depths like the grooves of the annual mix.
export function YearArt() {
  const id = useId();
  return (
    <div className="year-art" aria-hidden="true">
      <svg viewBox="-200 -200 400 400" fill="none">
        <defs>
          <linearGradient id={id} x1="0%" y1="0%" x2="64%" y2="100%">
            {[
              "#8271ed",
              "#bfb0ff",
              "#FFF5BA",
              "#ffbb50",
              "#bbffbe",
              "#485128",
              "#9cfcde",
              "#b7a5ff",
              "#6053ed",
            ].map((color, i) => (
              <stop key={color} offset={i / 8} stopColor={color} />
            ))}
          </linearGradient>
          <path
            id={id + "-ring"}
            d="M-148 12C-170-100-50-97 8-144C103-219 170-116 133-21C103 54 136 120 40 142C-39 160-129 110-148 12Z"
          />
        </defs>
        <g>
          {[1.95, 1.65, 1.37, 1.12, 0.9, 0.71].map((scale, i) => (
            <g key={i} transform={`rotate(${i * 3}) scale(${scale})`}>
              <use href={`#${id}-ring`} stroke={`url(#${id})`} strokeWidth="17" />
              <use href={`#${id}-ring`} stroke="#100933" strokeOpacity=".36" strokeWidth="7" />
              <use href={`#${id}-ring`} stroke="#fffacc" strokeOpacity=".75" strokeWidth="2" />
            </g>
          ))}
        </g>
      </svg>
    </div>
  );
}
