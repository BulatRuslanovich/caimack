// SPDX-License-Identifier: AGPL-3.0-only
import { useMutation, useQueryClient } from "@tanstack/react-query";
import {
  CircleArrowDownIcon,
  DownloadIcon,
  FolderOpenIcon,
  RefreshCwIcon,
  XIcon,
} from "lucide-react";
import { useState, type FormEvent } from "react";
import { BrandWordmark } from "@/components/Brand";
import { EmptyState } from "@/components/EmptyState";
import { Loading } from "@/components/Loading";
import { TrackCover } from "@/components/Cover";
import { Button } from "@/components/ui/button";
import { MenuItem } from "@/components/track-menu/MenuPrimitives";
import { useI18n } from "@/contexts/I18nContext";
import { usePlayerActions } from "@/contexts/PlayerContext";
import { useToast } from "@/lib/useToast";
import type { Locale } from "@/lib/i18n";
import type { Track } from "@/lib/types";
import { formatDuration } from "@/lib/format";
import {
  availableSource,
  desktopRequest,
  isDesktop,
  refreshDesktop,
  useDesktopStatus,
  useDesktopDownloaded,
  type DesktopStatus,
  type Transfer,
} from "./api";

const downloadsTitle = (locale: Locale) => (locale === "ru" ? "Загрузки" : "Downloads");

function useCopy() {
  const { locale } = useI18n();
  return (en: string, ru: string) => (locale === "ru" ? ru : en);
}

type Command = { path: string; body?: unknown } | { removeIds: string[] };

function useDesktopCommand() {
  const { notifyError } = useToast();
  const client = useQueryClient();
  return useMutation({
    meta: { handlesError: true },
    mutationFn: (command: Command) => {
      if ("removeIds" in command) {
        return Promise.all(command.removeIds.map((id) => desktopRequest("/downloads/" + id, {})));
      }
      return desktopRequest(command.path, command.body ?? {});
    },
    onError: (error) => notifyError(error),
    onSettled: async (_value, _error, command) => {
      await refreshDesktop().catch(() => {});
      if ("path" in command && command.path.startsWith("/sync")) void client.invalidateQueries();
    },
  });
}

export function ConnectionForm({ locale, initial }: { locale: Locale; initial?: DesktopStatus }) {
  const ru = locale === "ru";
  const [server, setServer] = useState(initial?.server ?? "");
  const [allowHttp, setAllowHttp] = useState(initial?.allowHttp ?? false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function connect(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    setError(null);
    setBusy(true);
    try {
      await desktopRequest("/connection", { server: server.trim(), allowHttp });
      location.replace("/");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : String(reason));
      setBusy(false);
    }
  }

  const form = (
    <form onSubmit={connect} className="flex flex-col gap-4">
      <label className="flex flex-col gap-2 text-sm">
        {ru ? "Адрес сервера Caimack" : "Caimack server address"}
        <input
          required
          type="url"
          className="rounded-md border border-border bg-background px-3 py-2"
          placeholder="https://music.example.com"
          value={server}
          onChange={(event) => setServer(event.target.value)}
          disabled={busy}
        />
      </label>
      <label className="flex items-center gap-2 text-sm text-muted-foreground">
        <input
          type="checkbox"
          checked={allowHttp}
          onChange={(event) => setAllowHttp(event.target.checked)}
        />
        {ru ? "Разрешить HTTP в локальной сети" : "Allow HTTP on the local network"}
      </label>
      {error && (
        <p role="alert" className="text-sm text-destructive">
          {error}
        </p>
      )}
      <Button
        type="submit"
        variant="primary"
        disabled={
          busy || (!!initial && server === initial.server && allowHttp === initial.allowHttp)
        }
      >
        {ru ? "Подключиться" : "Connect"}
      </Button>
    </form>
  );
  if (initial) return form;
  return (
    <main className="grid min-h-dvh place-items-center bg-background p-6">
      <div className="w-[min(26rem,100%)] rounded-lg bg-card p-6">
        <h1 className="mb-6 text-center">
          <BrandWordmark className="h-8" />
        </h1>
        {form}
      </div>
    </main>
  );
}

function transferLabel(copy: ReturnType<typeof useCopy>, transfer?: Transfer) {
  switch (transfer?.status) {
    case "complete":
      return copy("Remove download", "Удалить загрузку");
    case "failed":
      return copy("Retry download", "Повторить загрузку");
    case "queued":
    case "running":
      return copy("Cancel download", "Отменить загрузку");
    default:
      return copy("Download", "Скачать");
  }
}

export function DesktopTrackDownload({ track }: { track: Track }) {
  const copy = useCopy();
  const status = useDesktopStatus();
  const command = useDesktopCommand();
  if (!status || status.sync.enabled) return null;
  const transfer = status.downloads.find((item) => item.track.id === track.id);
  const add = !transfer || transfer.status === "failed";
  if (add && (!status.online || availableSource(status, track.id, track.mediaVersion))) return null;
  return (
    <MenuItem
      disabled={command.isPending}
      onSelect={() => {
        command.mutate(
          add
            ? { path: "/downloads", body: { tracks: [track] } }
            : { path: "/downloads/" + track.id, body: {} },
        );
      }}
    >
      {transfer?.status === "complete" ? (
        <CircleArrowDownIcon size={16} className="text-primary" />
      ) : add ? (
        <DownloadIcon size={16} />
      ) : (
        <XIcon size={16} />
      )}
      {transferLabel(copy, transfer)}
    </MenuItem>
  );
}

export function DesktopCollectionDownload({
  tracks,
  artist,
  total = tracks.length,
}: {
  tracks: Track[];
  artist?: string;
  total?: number;
}) {
  const copy = useCopy();
  const status = useDesktopStatus();
  const command = useDesktopCommand();
  if (!isDesktop || !status?.online || status.sync.enabled || !total) return null;
  const ids = new Set(tracks.map((track) => track.id));
  const transfers = status.downloads.filter(
    ({ track, status }) =>
      status !== "failed" &&
      (ids.has(track.id) ||
        (!!artist &&
          (track.artistId === artist || track.artists?.some((credit) => credit.id === artist)))),
  );
  const managed = new Set(transfers.map(({ track }) => track.id));
  const mirrored = tracks.filter(
    (track) => !managed.has(track.id) && availableSource(status, track.id, track.mediaVersion),
  ).length;
  total -= mirrored;
  if (total <= 0) return null;
  const starting =
    command.isPending &&
    command.variables &&
    "path" in command.variables &&
    command.variables.path === "/downloads";
  const pending = starting || transfers.some((item) => item.status !== "complete");
  const complete = !pending && transfers.length >= total;
  const progress = transfers.some((item) => item.status === "running" && !item.total)
    ? null
    : transfers.reduce((sum, item) => sum + (transferProgress(item) ?? 0), 0) / total;
  const label = complete
    ? copy("Remove collection downloads", "Удалить загрузки коллекции")
    : pending
      ? starting
        ? copy("Starting collection download", "Запуск загрузки коллекции")
        : copy("Cancel collection download", "Отменить загрузку коллекции")
      : copy("Download collection", "Скачать коллекцию");
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon-lg"
      className={complete ? "text-primary" : "text-muted-foreground"}
      data-collection-download={complete ? "complete" : pending ? "pending" : "available"}
      aria-label={label}
      title={label}
      disabled={command.isPending}
      onClick={() =>
        command.mutate(
          complete || pending
            ? { removeIds: transfers.map((item) => item.track.id) }
            : { path: "/downloads", body: artist ? { artist } : { tracks } },
        )
      }
    >
      {complete ? (
        <CircleArrowDownIcon size={22} />
      ) : pending ? (
        <DownloadProgress progress={progress} />
      ) : (
        <DownloadIcon size={22} />
      )}
    </Button>
  );
}

export function DownloadBadge({ id }: { id: string }) {
  const copy = useCopy();
  const downloaded = useDesktopDownloaded(id);
  const label = copy("Available offline", "Доступно без сети");
  return (
    <span
      className="grid size-3.5 shrink-0 place-items-center text-primary"
      title={downloaded ? label : undefined}
      aria-hidden={!downloaded}
      data-download-badge={downloaded || undefined}
    >
      {downloaded && (
        <CircleArrowDownIcon size={14} aria-hidden={false} role="img" aria-label={label} />
      )}
    </span>
  );
}

function transferProgress(transfer: Transfer) {
  return transfer.status === "complete"
    ? 1
    : transfer.total
      ? Math.min(1, transfer.bytes / transfer.total)
      : null;
}

function DownloadProgress({ progress }: { progress: number | null }) {
  const indeterminate = progress === null || progress <= 0;
  return (
    <svg
      aria-hidden="true"
      viewBox="0 0 24 24"
      fill="none"
      strokeWidth="2.5"
      className={indeterminate ? "size-[22px] motion-safe:animate-spin" : "size-[22px]"}
      data-download-progress={indeterminate ? "indeterminate" : "determinate"}
    >
      <circle cx="12" cy="12" r="9" className="stroke-raised" />
      <circle
        cx="12"
        cy="12"
        r="9"
        pathLength="1"
        transform="rotate(-90 12 12)"
        strokeLinecap="round"
        strokeDasharray={indeterminate ? "0.24 0.76" : "1"}
        strokeDashoffset={indeterminate ? 0 : 1 - Math.min(1, progress)}
        className="stroke-primary motion-safe:transition-[stroke-dashoffset] motion-safe:duration-300"
      />
    </svg>
  );
}

const size = (bytes: number) => (bytes / (1024 * 1024)).toFixed(bytes < 10 * 1024 * 1024 ? 1 : 0);

function DownloadRow({
  transfer,
  play,
  syncEnabled,
}: {
  transfer: Transfer;
  play: () => void;
  syncEnabled: boolean;
}) {
  const copy = useCopy();
  const command = useDesktopCommand();
  const { track, status, bytes, error } = transfer;
  const add = status === "failed";
  return (
    <li className="flex items-center gap-3 rounded-md bg-card p-3">
      <TrackCover track={track} size={44} />
      <div className="flex min-w-0 flex-1 flex-col">
        <button
          className="truncate text-left font-medium"
          onClick={play}
          disabled={status !== "complete"}
        >
          {track.title}
        </button>
        <span className="truncate text-sm text-muted-foreground">{track.artistName}</span>
        {error && <span className="text-xs text-destructive">{error}</span>}
      </div>
      <span className="text-xs text-muted-foreground">
        {size(bytes)} {copy("MiB", "МиБ")}
      </span>
      <span className="text-sm text-muted-foreground tabular-nums">
        {formatDuration(track.durationSeconds)}
      </span>
      <DownloadBadge id={track.id} />
      <Button
        variant="ghost"
        size="icon-lg"
        className="shrink-0 text-muted-foreground"
        aria-label={transferLabel(copy, transfer)}
        title={transferLabel(copy, transfer)}
        disabled={command.isPending || (syncEnabled && add)}
        onClick={() =>
          command.mutate(
            add
              ? { path: "/downloads", body: { tracks: [track] } }
              : { path: "/downloads/" + track.id },
          )
        }
      >
        {add ? (
          <DownloadIcon size={18} />
        ) : status === "complete" ? (
          <XIcon size={18} />
        ) : (
          <DownloadProgress progress={transferProgress(transfer)} />
        )}
      </Button>
    </li>
  );
}

function syncError(message: string, copy: ReturnType<typeof useCopy>) {
  if (/401|403/.test(message))
    return copy("Sign in again and retry.", "Войдите снова и повторите синхронизацию.");
  if (/ENOSPC/.test(message))
    return copy("Free up disk space and retry.", "Освободите место на диске и повторите попытку.");
  if (/certificate|SSL|TLS/i.test(message))
    return copy(
      "Check the server certificate and address.",
      "Проверьте сертификат и адрес сервера.",
    );
  if (/Update Caimack/.test(message))
    return copy(
      "Update the server to sync over HTTPS.",
      "Обновите сервер для синхронизации по HTTPS.",
    );
  if (/redirect|account|binding|owner|server changed/i.test(message))
    return copy(
      "Check the server address and account before retrying.",
      "Перед повтором проверьте адрес сервера и аккаунт.",
    );
  if (/local address/i.test(message))
    return copy(
      "Connect to your local network or configure HTTPS.",
      "Подключитесь к локальной сети или настройте HTTPS.",
    );
  const http = message.match(/HTTP (\d+)/)?.[1];
  if (http)
    return (
      "HTTP " +
      http +
      ". " +
      copy("Check the server and retry later.", "Проверьте сервер и повторите позже.")
    );
  if (/checksum|invalid|incomplete|manifest|snapshot|state|corrupt|gzip|JSON/i.test(message))
    return copy(
      "Invalid library data. Run Check and repair.",
      "Повреждены данные медиатеки. Нажмите «Проверить и восстановить».",
    );
  return copy(
    message + " Check your connection and music folder, then retry.",
    "Проверьте подключение и доступ к папке с музыкой, затем повторите попытку.",
  );
}

export function DownloadsPage() {
  const { locale } = useI18n();
  const copy = useCopy();
  const status = useDesktopStatus();
  const { playTrack } = usePlayerActions();
  const command = useDesktopCommand();
  if (!status) return <Loading />;
  const { downloads, sync } = status;
  const downloaded = downloads
    .filter((item) => item.status === "complete")
    .map((item) => item.track);
  const usage = sync.size + downloads.reduce((total, item) => total + item.bytes, 0);
  return (
    <div className="flex flex-col gap-6">
      <header>
        <h1 className="text-3xl">{downloadsTitle(locale)}</h1>
        <p className="mt-1 text-muted-foreground">
          {size(usage)} {copy("MiB on disk", "МиБ на диске")}
        </p>
        {!status.online && (
          <p role="status" className="text-sm text-muted-foreground">
            {copy("Server unavailable", "Сервер недоступен")}
          </p>
        )}
      </header>
      <section
        className="flex flex-col gap-4 rounded-lg bg-card p-4"
        aria-labelledby="library-sync-heading"
      >
        <h2 id="library-sync-heading" className="text-xl">
          {copy("Library synchronization", "Синхронизация медиатеки")}
        </h2>
        <div className="flex flex-wrap items-center gap-3">
          <Button
            variant="secondary"
            disabled={command.isPending || sync.running}
            onClick={() => command.mutate({ path: "/sync/folder" })}
          >
            <FolderOpenIcon size={16} /> {copy("Choose folder", "Выбрать папку")}
          </Button>
          {sync.folder && (
            <span className="min-w-0 break-all text-sm text-muted-foreground">{sync.folder}</span>
          )}
        </div>
        <div className="flex flex-wrap items-start gap-4">
          <label className="flex min-w-0 flex-col gap-1">
            {copy("Sync network", "Сеть синхронизации")}
            <select
              className="max-w-full rounded-md border bg-background p-2 text-sm"
              disabled={command.isPending}
              value={sync.remote ? "https" : "lan"}
              onChange={(event) =>
                command.mutate({
                  path: "/sync/config",
                  body: { remote: event.target.value === "https" },
                })
              }
            >
              <option value="lan">{copy("Local network only", "Только локальная сеть")}</option>
              <option value="https" disabled={!status.server?.startsWith("https://")}>
                {copy("Local network and internet (HTTPS)", "Локальная сеть и интернет (HTTPS)")}
              </option>
            </select>
          </label>
          {sync.remote && (
            <label className="flex flex-col gap-1">
              {copy("When to sync", "Когда синхронизировать")}
              <select
                className="rounded-md border bg-background p-2 text-sm"
                disabled={command.isPending}
                value={sync.manual ? "manual" : "auto"}
                onChange={(event) =>
                  command.mutate({
                    path: "/sync/config",
                    body: { manual: event.target.value === "manual" },
                  })
                }
              >
                <option value="auto">{copy("Automatically", "Автоматически")}</option>
                <option value="manual">{copy("Manually only", "Только вручную")}</option>
              </select>
            </label>
          )}
        </div>
        {sync.remote ? (
          <p className="text-sm text-muted-foreground">
            {copy(
              "Uses the computer’s current connection, including mobile hotspots.",
              "Используется текущее подключение компьютера, включая раздачу с телефона.",
            )}
          </p>
        ) : (
          !status.server?.startsWith("https://") && (
            <p className="text-sm text-muted-foreground">
              {copy(
                "Set an HTTPS server address to sync over the internet.",
                "Для синхронизации через интернет укажите адрес сервера с HTTPS.",
              )}
            </p>
          )
        )}
        <label className="flex items-center gap-2">
          <input
            type="checkbox"
            checked={sync.enabled}
            disabled={!sync.folder || command.isPending}
            onChange={(event) =>
              command.mutate({ path: "/sync/config", body: { enabled: event.target.checked } })
            }
          />
          {copy("Keep a full offline library", "Хранить полную медиатеку офлайн")}
        </label>
        {sync.confirmation && (
          <div
            role="alert"
            className="flex max-w-prose flex-col gap-2 border-l-2 border-primary pl-4"
          >
            <strong>{copy("Download originals over HTTPS?", "Скачать оригиналы по HTTPS?")}</strong>
            <p className="text-sm">
              {sync.confirmation.count} {copy("tracks", "треков")} · ≈{" "}
              {size(sync.confirmation.bytes)} {copy("MiB", "МиБ")} ·{" "}
              {copy("Free space", "Свободно")} {size(sync.confirmation.free)} {copy("MiB", "МиБ")}.{" "}
              {copy(
                "Artwork and other data need additional space.",
                "Обложки и другие данные займут дополнительное место.",
              )}
            </p>
            <div className="flex flex-wrap gap-2">
              <Button
                disabled={command.isPending}
                onClick={() => command.mutate({ path: "/sync/confirm", body: { accepted: true } })}
              >
                {copy("Download", "Скачать")}
              </Button>
              <Button
                variant="secondary"
                disabled={command.isPending}
                onClick={() => command.mutate({ path: "/sync/confirm", body: { accepted: false } })}
              >
                {copy("Cancel and pause", "Отменить и поставить на паузу")}
              </Button>
            </div>
          </div>
        )}
        {sync.enabled && !sync.confirmation && (
          <div className="flex flex-wrap items-center gap-3">
            <Button
              variant="secondary"
              size="sm"
              disabled={sync.running || command.isPending}
              onClick={() => command.mutate({ path: "/sync/run" })}
            >
              <RefreshCwIcon size={16} aria-hidden /> {copy("Sync now", "Синхронизировать сейчас")}
            </Button>
            <Button
              variant="ghost"
              size="sm"
              disabled={sync.running || command.isPending}
              onClick={() => command.mutate({ path: "/sync/run", body: { repair: true } })}
            >
              {copy("Check and repair", "Проверить и восстановить")}
            </Button>
            <Button
              variant="ghost"
              size="sm"
              disabled={sync.paused || command.isPending}
              onClick={() => command.mutate({ path: "/sync/pause" })}
            >
              {copy("Pause", "Пауза")}
            </Button>
          </div>
        )}
        <div className="flex flex-col gap-1 text-sm text-muted-foreground" aria-live="polite">
          {sync.enabled && (
            <span className="text-foreground">
              {
                {
                  checking: copy("Checking library", "Проверяем медиатеку"),
                  sending: copy("Sending changes", "Отправляем изменения"),
                  files: copy("Downloading files", "Скачиваем файлы"),
                  waiting: copy("Waiting for an allowed network", "Ожидаем разрешённую сеть"),
                  paused: copy("Paused", "Приостановлено"),
                  login: copy("Sign in required", "Требуется вход"),
                  ready: copy("Synchronized", "Синхронизировано"),
                  error: copy("Sync failed", "Ошибка синхронизации"),
                  confirm: "",
                }[sync.phase]
              }
            </span>
          )}
          {sync.running && sync.phase === "files" && (
            <>
              <span className="tabular-nums">
                {sync.completed} / {sync.total} · {size(sync.bytes)} / {size(sync.trackBytes)}{" "}
                {copy("MiB", "МиБ")}
              </span>
              <progress
                className="w-full"
                aria-label={copy("Audio download", "Загрузка аудио")}
                max={sync.trackBytes || undefined}
                value={sync.trackBytes ? sync.bytes : undefined}
              />
            </>
          )}
          {sync.checkedAt && (
            <span>
              {copy("Last check", "Последняя проверка")} ·{" "}
              {new Date(sync.checkedAt).toLocaleString(locale)}
            </span>
          )}
          {sync.lastAt && (
            <span>
              {copy("Last completed update", "Последнее полное обновление")} ·{" "}
              {new Date(sync.lastAt).toLocaleString(locale)}
            </span>
          )}
          {sync.enabled && (
            <span>
              {copy("Pending changes", "Изменений в очереди")} {sync.pending} ·{" "}
              {copy("Unfinished files", "Незавершённых файлов")} {sync.unfinished}
            </span>
          )}
          {sync.error && (
            <span role="alert" className="text-destructive">
              {syncError(sync.error, copy)}
            </span>
          )}
        </div>
        {!!sync.rejected.length && (
          <details>
            <summary>
              {copy("Rejected changes", "Отклонённые изменения")} ({sync.rejected.length})
            </summary>
            <ul>
              {sync.rejected.map((item) => (
                <li key={item.id}>{item.message}</li>
              ))}
            </ul>
          </details>
        )}
      </section>
      <label className="flex items-center gap-2">
        <input
          type="checkbox"
          checked={status.autoDownloads}
          disabled={sync.enabled || command.isPending}
          onChange={(event) =>
            command.mutate({ path: "/auto-downloads", body: { enabled: event.target.checked } })
          }
        />
        {copy(
          "Automatically download Daily Mix and recent favourites",
          "Скачивать Микс дня и последние избранные треки",
        )}
      </label>
      <section>
        <h2 className="mb-3 text-xl">{copy("Individual downloads", "Отдельные загрузки")}</h2>
        {downloads.length ? (
          <ul className="flex flex-col gap-2">
            {downloads.map((transfer) => (
              <DownloadRow
                key={transfer.track.id}
                transfer={transfer}
                syncEnabled={sync.enabled}
                play={() => playTrack(transfer.track, downloaded)}
              />
            ))}
          </ul>
        ) : (
          <EmptyState title={copy("No individual downloads", "Нет отдельных загрузок")} />
        )}
      </section>
      <section className="flex max-w-md flex-col gap-3">
        <h2 className="text-xl">{copy("Server connection", "Подключение к серверу")}</h2>
        <ConnectionForm locale={locale} initial={status} />
      </section>
      <label className="flex items-center gap-2">
        <input
          type="checkbox"
          checked={status.keepInTray}
          disabled={command.isPending}
          onChange={(event) =>
            command.mutate({ path: "/window", body: { keepInTray: event.target.checked } })
          }
        />
        {copy(
          "Keep Caimack running in the tray when the window closes",
          "Оставлять Caimack в трее после закрытия окна",
        )}
      </label>
    </div>
  );
}
