// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useRecommendations } from "@/lib/useRecommendations";
import { useBookLibrary } from "@/contexts/AudiobookContext";
import { useMutation } from "@tanstack/react-query";
import { Disc3Icon, LogOutIcon, Mic2Icon, Music2Icon } from "lucide-react";
import { PrefetchLink as Link } from "@/components/PrefetchLink";
import { usePathname, useSearchParams } from "next/navigation";
import { cn } from "@/lib/cn";
import { isActivePath, libraryNav, primaryNav, serviceNav, type NavEntry } from "@/lib/navigation";
import { useAuth } from "@/contexts/AuthContext";
import { useUpload } from "@/contexts/UploadContext";
import { useT } from "@/contexts/I18nContext";
import { BrandMark, BrandWordmark } from "./Brand";
import { Pin } from "./Pin";
import { Button } from "./ui/button";

const catalog: NavEntry[] = [
  { href: "/search?tab=tracks", labelKey: "nav.tracks", icon: Music2Icon },
  { href: "/search?tab=albums", labelKey: "nav.albums", icon: Disc3Icon },
  { href: "/search?tab=artists", labelKey: "nav.artists", icon: Mic2Icon },
];

export function NavLink({
  entry,
  onNavigate,
  compact = false,
  current,
}: {
  current?: string;
  entry: NavEntry;
  onNavigate?: () => void;
  compact?: boolean;
}) {
  const t = useT();
  const pathname = usePathname();
  const active = current ? current === entry.href : isActivePath(pathname, entry.href);
  const Icon = entry.icon;
  const label = t(entry.labelKey);

  return (
    <Link
      href={entry.href}
      aria-label={label}
      aria-current={active ? "page" : undefined}
      title={label}
      onClick={onNavigate}
      className={cn(
        "sidebar-nav-link focus-visible:-outline-offset-2 flex items-center gap-3 rounded-md px-3 py-2 text-body font-medium text-muted-foreground transition-colors duration-150 ease-brand hover:bg-raised hover:text-foreground hover:no-underline",
        compact && "py-1.5 text-[0.8125rem] text-faint",
        active && "bg-primary-soft text-primary hover:text-primary",
      )}
    >
      <Icon size={compact ? 17 : 20} strokeWidth={active ? 2.25 : 1.75} />
      <span className="sidebar-label flex-1">{label}</span>
      {entry.href === "/search" && (
        <kbd
          aria-hidden="true"
          className="sidebar-label inline-grid size-5 place-items-center rounded-sm border border-border-strong font-sans text-xs leading-none"
        >
          /
        </kbd>
      )}
      {entry.href === "/upload" && <UploadBadge />}
    </Link>
  );
}

function UploadBadge() {
  const t = useT();
  const { progress } = useUpload();

  if (progress === null) return null;

  return (
    <span
      role="status"
      aria-label={t("upload.uploading", { progress: progress.percent })}
      className="sidebar-upload-badge rounded-full bg-primary px-1.5 py-0.5 text-2xs font-semibold text-primary-foreground tabular-nums"
    >
      {progress.percent}%
    </span>
  );
}

export function AccountRow() {
  const t = useT();
  const { user, signOut } = useAuth();
  const signingOut = useMutation({ mutationFn: signOut });

  if (!user) return null;

  return (
    <div className="sidebar-account flex items-center gap-2">
      <span
        aria-hidden="true"
        className="grid size-8 shrink-0 place-items-center rounded-full bg-raised text-xs font-semibold uppercase"
      >
        {user.username.slice(0, 1)}
      </span>
      <span
        className="sidebar-label min-w-0 flex-1 truncate text-sm font-medium"
        title={user.username}
      >
        {user.username}
      </span>
      <Button
        variant="ghost"
        size="icon"
        onClick={() => signingOut.mutate()}
        disabled={signingOut.isPending}
        aria-label={t("nav.signOut")}
        title={t("nav.signOut")}
      >
        <LogOutIcon size={16} />
      </Button>
    </div>
  );
}

function NavGroup({
  label,
  entries,
  compact = false,
  className,
  current,
}: {
  current?: string;
  label?: string;
  entries: NavEntry[];
  compact?: boolean;
  className?: string;
}) {
  return (
    <div className={cn("flex flex-col gap-0.5", compact && "gap-0", className)}>
      {label && (
        <p className="sidebar-label px-3 pb-2 text-(length:--label-size) font-semibold tracking-widest text-faint uppercase">
          {label}
        </p>
      )}
      {entries.map((entry) => (
        <NavLink key={entry.href} entry={entry} compact={compact} current={current} />
      ))}
    </div>
  );
}

export function Sidebar() {
  const pathname = usePathname();
  const tab = useSearchParams().get("tab");
  const category =
    pathname === "/search"
      ? catalog.find((entry) => entry.href === `/search?tab=${tab}`)
      : undefined;
  const recommendations = useRecommendations();
  const { enabled: audiobooks } = useBookLibrary();

  const t = useT();
  const { isAdmin } = useAuth();

  return (
    <aside
      className={cn(
        "app-sidebar flex min-h-0 flex-col gap-5 overflow-y-auto px-[var(--sidebar-inset,0.75rem)] pt-5 pb-4 [grid-area:sidebar] max-md:hidden",
        "[@media(max-height:52rem)]:gap-4 [@media(max-height:52rem)]:pt-4 [@media(max-height:52rem)]:pb-3",
      )}
    >
      <Link
        href="/"
        aria-label={t("nav.home")}
        className="sidebar-brand flex items-center px-3 hover:no-underline"
      >
        <Pin>
          <BrandMark className="sidebar-mark hidden size-7" />
          <BrandWordmark className="sidebar-label" />
        </Pin>
      </Link>

      <nav
        aria-label={t("nav.main")}
        className="flex min-h-0 flex-1 flex-col gap-5 overflow-y-auto [@media(max-height:52rem)]:gap-3"
      >
        <NavGroup entries={primaryNav(audiobooks)} current={category?.href} />
        <NavGroup
          label={t("nav.quickAccess")}
          entries={libraryNav.filter((entry) => entry.href !== "/map" || recommendations)}
        />
        <NavGroup label={t("nav.catalog")} entries={catalog} current={category?.href ?? pathname} />
        <div className="mt-auto flex flex-col gap-1 border-t border-border pt-3 [@media(max-height:48rem)]:pt-1.5">
          <NavGroup entries={serviceNav(isAdmin)} compact />
        </div>
      </nav>

      <div className="px-1">
        <AccountRow />
      </div>
    </aside>
  );
}
