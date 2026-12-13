// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { MusicIcon } from "lucide-react";
import { useState } from "react";
import { cn } from "@/lib/cn";

export function ProviderArtwork({ url, className }: { url?: string | null; className?: string }) {
  const [failedUrl, setFailedUrl] = useState<string>();
  return (
    <span
      aria-hidden
      className={cn("grid place-items-center overflow-hidden bg-raised text-faint", className)}
    >
      {url && url !== failedUrl ? (
        <img
          src={url}
          alt=""
          loading="lazy"
          referrerPolicy="no-referrer"
          onError={() => setFailedUrl(url)}
          className="size-full object-cover"
        />
      ) : (
        <MusicIcon size={19} />
      )}
    </span>
  );
}
