// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { LibrarySaveButton } from "@/components/LibrarySaveButton";
import dynamic from "next/dynamic";
import { useQuery } from "@tanstack/react-query";
import { useParams } from "next/navigation";
import { useRef, useState } from "react";
import { artistImageUrl } from "@/lib/media";
import { queries } from "@/lib/queries";
import { smoothUnlessReduced } from "@/lib/scroll";
import { useEntityOpened } from "@/lib/useEntityOpened";
import { useInvalidate } from "@/lib/useInvalidate";
import { usePage } from "@/lib/usePage";
import { RankedList } from "@/components/collection/RankedList";
import { ArtistCover } from "@/components/Cover";
import { DetailHeader } from "@/components/DetailHeader";
import { AlbumCard } from "@/components/MediaCard";
import { CardGrid, Section } from "@/components/PageHeader";
import { Shelf } from "@/components/Shelf";
import { Pagination } from "@/components/PageToolbar";
import { PlayAllButton } from "@/components/PlayAllButton";
import { RadioButton } from "@/components/RadioButton";
import { ShuffleButton } from "@/components/ShuffleButton";
import { Query } from "@/components/Query";
import { TrackList } from "@/components/TrackList";
import { isDesktop } from "@/desktop/api";
import { DesktopCollectionDownload } from "@/desktop/offline";
import { Button } from "@/components/ui/button";
import { PencilIcon } from "lucide-react";
import { useAuth } from "@/contexts/AuthContext";
import { useT } from "@/contexts/I18nContext";

const EditArtistDialog = dynamic(() =>
  import("@/components/EditArtistDialog").then((m) => m.EditArtistDialog),
);

const GRID_THRESHOLD = 6;
const TOP_TRACKS = 10;

function scrollToTracks(section: HTMLElement | null) {
  if (!section) return;
  const behavior = smoothUnlessReduced();
  const main = section.closest("main");
  if (main && behavior === "smooth") {
    // A shorter last page would clamp scrollTop halfway through the animation.
    section.style.minHeight = `${section.offsetHeight}px`;
    const release = () => {
      section.style.removeProperty("min-height");
      main.removeEventListener("scrollend", release);
      clearTimeout(timeout);
    };
    const timeout = setTimeout(release, 1500);
    main.addEventListener("scrollend", release);
  }
  section.scrollIntoView({ block: "start", behavior });
}

export function ArtistPage() {
  const t = useT();
  const { isAdmin } = useAuth();
  const invalidate = useInvalidate();

  const id = useParams<{ id: string }>().id;
  const [page, setPage] = usePage([id]);
  const tracksRef = useRef<HTMLElement>(null);
  const [editing, setEditing] = useState(false);

  useEntityOpened("artistOpened", id);

  const artist = useQuery(queries.artist(id, page));
  const firstPage = useQuery({ ...queries.artist(id), enabled: page > 1 });
  const playbackTracks = firstPage.data?.tracks.items ?? [];
  const showTop = (firstPage.data?.tracks.total ?? 0) > TOP_TRACKS;
  const tracks = artist.data?.tracks;
  const trackSection = tracks && (
    <Section
      title={t("nav.tracks")}
      ref={tracksRef}
      className={
        tracks.totalPages > 1
          ? "min-h-[calc(100dvh-4rem)] scroll-mt-[calc(var(--garland-inset,0px)+1rem)]"
          : undefined
      }
    >
      <TrackList tracks={tracks.items} showArtist={false} />
      <Pagination
        result={tracks}
        onChange={setPage}
        scrollOnChange={() => scrollToTracks(tracksRef.current)}
      />
    </Section>
  );

  return (
    <Query result={artist}>
      {(detail) => (
        <div className="flex min-w-0 flex-col gap-6">
          <DetailHeader
            kind={t("artists.kind")}
            title={detail.name}
            round
            backdrop={artistImageUrl({
              artistId: detail.id,
              hasImage: detail.hasImage,
              variant: "thumb",
            })}
            art={
              <ArtistCover
                artist={detail}
                variant="full"
                sizes="(min-width: 56.25rem) 280px, 128px"
              />
            }
            description={detail.genres?.join(" · ")}
            facts={[
              detail.albums.length > 0 && t("count.albums", { count: detail.albums.length }),
              t("count.tracks", { count: detail.tracks.total }),
            ]}
            actions={
              <>
                <PlayAllButton tracks={playbackTracks} name={detail.name} />
                {playbackTracks.length > 1 && <ShuffleButton tracks={playbackTracks} />}
                {playbackTracks.length > 0 && <RadioButton seed={playbackTracks[0]} />}
              </>
            }
            trailingActions={
              <>
                <LibrarySaveButton kind="artist" id={id} />
                {isDesktop && (
                  <DesktopCollectionDownload
                    tracks={detail.tracks.items}
                    artist={detail.id}
                    total={detail.tracks.total}
                  />
                )}
                {isAdmin && (
                  <Button
                    variant="ghost"
                    size="icon"
                    onClick={() => setEditing(true)}
                    aria-label={t("action.edit")}
                    title={t("action.edit")}
                  >
                    <PencilIcon size={18} />
                  </Button>
                )}
              </>
            }
          />

          {showTop && (
            <Section title={t("artists.topTracks")}>
              <RankedList tracks={playbackTracks.slice(0, TOP_TRACKS)} showArtist={false} />
            </Section>
          )}

          {!showTop && trackSection}

          {detail.albums.length > 0 &&
            (detail.albums.length < GRID_THRESHOLD ? (
              <Shelf title={t("artists.discography")}>
                {detail.albums.map((album) => (
                  <AlbumCard key={album.id} album={album} />
                ))}
              </Shelf>
            ) : (
              <Section title={t("artists.discography")}>
                <CardGrid>
                  {detail.albums.map((album) => (
                    <AlbumCard key={album.id} album={album} />
                  ))}
                </CardGrid>
              </Section>
            ))}

          {showTop && trackSection}

          {editing && (
            <EditArtistDialog
              artist={{ id: detail.id, name: detail.name, hasImage: detail.hasImage }}
              onClose={() => setEditing(false)}
              onSaved={() => invalidate("library")}
            />
          )}
        </div>
      )}
    </Query>
  );
}
