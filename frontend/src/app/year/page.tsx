// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQuery } from "@tanstack/react-query";
import { ArrowUpRightIcon, CheckIcon, PauseIcon, PlayIcon } from "lucide-react";
import { PrefetchLink } from "@/components/PrefetchLink";
import { useRouter } from "next/navigation";
import {
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type CSSProperties,
  type Ref,
} from "react";
import { AlbumCover, ArtistCover, Cover, TrackCover } from "@/components/Cover";
import { Loading } from "@/components/Loading";
import { ShareRecap } from "@/components/recap/ShareRecap";
import { Story, type Slide } from "@/components/recap/Story";
import { YearArt } from "@/components/recap/YearArt";
import {
  ArtistRace,
  Galaxy,
  YearNumber,
  YearSound,
  activeMonths,
} from "@/components/recap/YearMotion";
import { useI18n, useT } from "@/contexts/I18nContext";
import { canPlayLocally, usePlayableTracks } from "@/desktop/api";
import { useBrowserOffline } from "@/lib/useBrowserOffline";
import { formatArtists, genreName } from "@/lib/format";
import { useCollectionPlayback } from "@/lib/playback/usePlayback";
import { queries } from "@/lib/queries";
import { intensity, yearPreviews, type yearQuiz } from "@/lib/recap";
import type { Track, YearRecap, YearSong, YearStory } from "@/lib/types";
import { useFormat } from "@/lib/useFormat";

type Mix = YearRecap["playlists"][number];

export default function YearPage() {
  const router = useRouter();
  const recap = useQuery(queries.yearRecap());
  const story = recap.data?.story;
  const missing = !story && (recap.isError || recap.data !== undefined);
  const browserOffline = useBrowserOffline();
  useEffect(() => {
    if (missing) {
      if (browserOffline) location.replace("/");
      else router.replace("/");
    }
  }, [missing, browserOffline, router]);
  if (!story)
    return (
      <div className="recap-stage grid place-items-center">
        <Loading />
      </div>
    );
  return (
    <YearDeck
      key={story.year}
      story={story}
      mix={recap.data?.playlists.find((p) => p.year === story.year)}
      onClose={() => (browserOffline ? location.replace("/") : router.push("/"))}
    />
  );
}

function YearDeck({ story, mix, onClose }: { story: YearStory; mix?: Mix; onClose: () => void }) {
  // A background refresh must not reorder a live quiz or the album stack.
  const [data] = useState(story);
  const { t, locale } = useI18n();
  const format = useFormat();
  const [answer, setAnswer] = useState<string>();
  const [record, setRecord] = useState(0);
  const [heard, setHeard] = useState<string[]>([]);
  const {
    year,
    topTracks,
    topArtists,
    topAlbums,
    firstTrack,
    listenedSeconds,
    topGenres,
    decade,
    listeningAge,
  } = data;
  const offline = useBrowserOffline();
  const playlist = useQuery({ ...queries.playlist(mix?.id ?? ""), enabled: !!mix && !offline });
  const playable = usePlayableTracks(playlist.data?.tracks ?? []);
  const tracks = offline ? [] : playable;
  const music = yearPreviews(data, tracks, answer, canPlayLocally);
  const { quiz } = music;
  const { hit } = quiz;
  const artist = topArtists[0];
  const portraitAlbum =
    artist && !artist.topTrack.hasCover
      ? topAlbums.find(({ album }) => album.artistId === artist.artist.id && album.hasCover)?.album
      : undefined;
  const current = topAlbums[record];
  const next = topAlbums.length > 1 ? topAlbums[(record + 1) % topAlbums.length] : undefined;
  const date = (iso: string) =>
    new Date(iso + "T12:00:00").toLocaleDateString(locale, { month: "long", day: "numeric" });
  const period = [date(data.fromDate), date(data.toDate)].join(" – ");
  const seconds = listenedSeconds < 60;
  const value = seconds ? listenedSeconds : Math.round(listenedSeconds / 60);
  const slides: Slide[] = [
    {
      key: "opening",
      label: t("year.intro", { year: String(year) }),
      seconds: 7,
      preview: music.opening,
      body: (
        <>
          <div className="year-fan" aria-hidden>
            {topTracks.slice(0, 3).map(({ track }, i) => (
              <div
                key={track.id}
                style={{ "--order": i - (Math.min(topTracks.length, 3) - 1) / 2 } as CSSProperties}
              >
                <TrackCover track={track} variant="full" />
              </div>
            ))}
          </div>
          <h2 className="year-chrome">{year}</h2>
          <p className="year-kicker">{t("year.tagline")}</p>
        </>
      ),
    },
    {
      key: "first",
      label: t("year.first"),
      preview: music.first,
      body: (
        <>
          <p className="year-label">{t("year.first")}</p>
          <Sleeve track={firstTrack} />
          <p>
            <strong>{date(data.firstDate)}</strong>
          </p>
        </>
      ),
    },
    {
      key: "minutes",
      label: t("year.time"),
      preview: music.minutes,
      body: (
        <>
          <p className="year-label">{t("year.time")}</p>
          <h2
            className="year-chrome year-number"
            style={
              {
                "--number-size": `${Math.min(28, 124 / (String(value).length + 1))}cqw`,
              } as CSSProperties
            }
          >
            <YearNumber value={value} />
          </h2>
          <p className="year-kicker">
            {t(seconds ? "recap.time.seconds" : "recap.time.minutes", { count: value })}
          </p>
          <p>
            {listenedSeconds >= 86400
              ? t("year.days", {
                  days: (listenedSeconds / 86400).toLocaleString(locale, {
                    maximumFractionDigits: 1,
                  }),
                })
              : format.totalDuration(listenedSeconds)}
          </p>
        </>
      ),
    },
    {
      key: "scale",
      label: t("year.size"),
      preview: music.scale,
      body: (
        <>
          <h2>{t("year.size")}</h2>
          <div className="year-metrics">
            <p>{t("count.tracks", { count: data.distinctTracks })}</p>
            <p>{t("count.artists", { count: data.distinctArtists })}</p>
            {!!data.distinctGenres && <p>{t("count.genres", { count: data.distinctGenres })}</p>}
          </div>
        </>
      ),
    },
  ];
  if (quiz.playable)
    slides.push({
      key: "quiz",
      label: t("year.quiz"),
      wait: !answer,
      seconds: 8,
      preview: music.hit,
      body: <HitQuiz quiz={quiz} answer={answer} onAnswer={setAnswer} />,
    });
  else
    slides.push({
      key: "hit",
      label: t(quiz.winners.length > 1 ? "year.winners" : "year.song"),
      preview: music.hit,
      seconds: 12,
      body: <HitResult quiz={quiz} />,
    });
  if (topTracks.length > 1)
    slides.push({
      key: "songs",
      label: t("year.songs"),
      preview: music.ranking,
      seconds: 11,
      body: (
        <>
          <h2>{t("year.songs")}</h2>
          <Ranking songs={topTracks} />
        </>
      ),
    });
  if (topArtists.length > 1)
    slides.push({
      key: "race",
      label: t(activeMonths(data).length > 1 ? "year.race" : "listening.artists"),
      preview: music.race,
      seconds: 12,
      body: <ArtistRace data={data} />,
    });
  if (artist)
    slides.push({
      key: "performer",
      label: t("year.artist"),
      preview: music.performer,
      seconds: 12,
      body: (
        <>
          <p className="year-label">{t("year.artist")}</p>
          <div className="year-sleeve year-portrait">
            <ArtistCover
              artist={artist.artist}
              variant="full"
              fallback={
                portraitAlbum ? (
                  <AlbumCover album={portraitAlbum} rounded variant="full" />
                ) : artist.topTrack.hasCover ? (
                  <TrackCover track={artist.topTrack} rounded variant="full" />
                ) : undefined
              }
            />
          </div>
          <h2>{artist.artist.name}</h2>
          <p>
            {t("recap.artist.together", { duration: format.totalDuration(artist.listenedSeconds) })}{" "}
            · {t("year.dayCount", { count: artist.days })}
          </p>
          <p>
            <strong>{t("year.favorite")}</strong>
            <br />
            {artist.topTrack.title}
          </p>
        </>
      ),
    });
  if (current)
    slides.push({
      key: "records",
      label: t("year.records"),
      preview: music.records[record],
      seconds: 14,
      body: (
        <>
          <p className="year-label">
            {t("year.records")} · {record + 1}/{topAlbums.length}
          </p>
          <button
            type="button"
            className="year-record"
            disabled={topAlbums.length < 2}
            aria-label={t("year.flip")}
            onClick={() => setRecord((i) => (i + 1) % topAlbums.length)}
          >
            {next && (
              <span className="year-next-record" aria-hidden>
                <AlbumCover album={next.album} variant="full" />
              </span>
            )}
            <span className="recap-record">
              <span className="recap-record-label">
                <AlbumCover album={current.album} />
              </span>
            </span>
            <span key={current.album.id}>
              <AlbumCover album={current.album} variant="full" />
            </span>
          </button>
          <h2>{current.album.title}</h2>
          <p>
            {current.album.artistName} · {t("recap.plays", { count: current.plays })}
          </p>
        </>
      ),
    });
  if (topGenres.length || decade)
    slides.push({
      key: "era",
      label: t("year.style"),
      preview: music.era,
      seconds: 11,
      body: (
        <>
          <p className="year-label">{t("year.style")}</p>
          {decade && <h2>{t("year.era", { decade: String(decade) })}</h2>}
          <div className="year-genres">
            {topGenres.map((g) => (
              <span key={g}>{genreName(g)}</span>
            ))}
          </div>
          {listeningAge && (
            <>
              <p className="year-kicker">{t("year.age")}</p>
              <strong className="year-number year-chrome">
                <YearNumber value={listeningAge} />
              </strong>
            </>
          )}
        </>
      ),
    });
  slides.push({
    key: "calendar",
    label: t("year.daysTitle"),
    preview: music.calendar,
    seconds: 11,
    body: (
      <>
        <p className="year-label">{t("recap.day.eyebrow")}</p>
        <h2>{date(data.busiestDay)}</h2>
        <p>
          {t("recap.day.note", { duration: format.totalDuration(Math.max(...data.daySeconds)) })}
        </p>
        <Calendar data={data} />
        <p>{period}</p>
        <p>
          {t("year.streak")}
          <br />
          <strong className="year-kicker">{t("year.dayCount", { count: data.streak })}</strong>
        </p>
      </>
    ),
  });
  if (data.galaxy.length)
    slides.push({
      key: "galaxy",
      label: t("year.galaxy"),
      preview: music.galaxy,
      seconds: 15,
      body: <Galaxy data={data} />,
    });
  slides.push({
    key: "finale",
    label: t("year.sum"),
    body: <Finale data={data} hit={hit.track} period={period} mix={mix} tracks={tracks} />,
  });
  return (
    <Story
      title={t("year.title")}
      date={
        <>
          {year}
          <span>{period}</span>
        </>
      }
      slides={slides}
      onClose={onClose}
      className="year-stage"
      onReplay={() => {
        setAnswer(undefined);
        setRecord(0);
        setHeard([]);
      }}
      controls={(slide) => (
        <YearSound
          scene={slide.key}
          track={slide.preview && !heard.includes(slide.preview.id) ? slide.preview : undefined}
          seconds={slide.seconds ?? 9}
          onHeard={(id) => setHeard((previous) => [...previous, id])}
        />
      )}
      backdrop={() => <YearArt />}
    />
  );
}

type Quiz = ReturnType<typeof yearQuiz>;

function HitQuiz({
  quiz,
  answer,
  onAnswer,
}: {
  quiz: Quiz;
  answer?: string;
  onAnswer: (id: string) => void;
}) {
  const t = useT();
  const [expanded, setExpanded] = useState(!!answer);
  const winner = useRef<HTMLButtonElement>(null);
  const art = useRef<HTMLDivElement>(null);
  const origin = useRef<DOMRect | undefined>(undefined);

  useEffect(() => {
    if (!answer || expanded) return;
    const reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const timer = window.setTimeout(
      () => {
        if (!reduce) origin.current = winner.current?.firstElementChild?.getBoundingClientRect();
        setExpanded(true);
      },
      reduce ? 0 : 480,
    );
    return () => clearTimeout(timer);
  }, [answer, expanded]);

  useLayoutEffect(() => {
    const node = art.current;
    const from = origin.current;
    if (!expanded || !node || !from) return;
    // Use the rotated box for its centre, but the original side length for the scale.
    const to = node.getBoundingClientRect();
    const x = from.left - to.left + (from.width - to.width) / 2;
    const y = from.top - to.top + (from.height - to.height) / 2;
    const animation = node.animate(
      [
        {
          transform: `translate(${x}px, ${y}px) scale(${from.width / node.offsetWidth}) rotate(0deg)`,
        },
        { transform: "translate(0,0) scale(1) rotate(-5deg)" },
      ],
      { duration: 580, easing: "cubic-bezier(.4,0,.2,1)", fill: "both" },
    );
    return () => animation.cancel();
  }, [expanded]);

  if (expanded) return <HitResult quiz={quiz} answer={answer} artRef={art} />;

  return (
    <>
      <p className="year-label">{t("year.quiz")}</p>
      <h2>{t("year.choose")}</h2>
      <div className="year-choices">
        {quiz.choices.map(({ track, plays }) => {
          const correct = plays === quiz.hit.plays;
          return (
            <button
              type="button"
              key={track.id}
              ref={track.id === quiz.hit.track.id ? winner : undefined}
              disabled={!!answer}
              data-expand={answer && track.id === quiz.hit.track.id ? true : undefined}
              onClick={(event) => {
                event.currentTarget.closest<HTMLElement>('[role="dialog"]')?.focus();
                onAnswer(track.id);
              }}
              data-result={
                answer ? (correct ? "right" : track.id === answer ? "wrong" : "other") : undefined
              }
            >
              <TrackCover track={track} size="var(--art)" variant="full" />
              <span>
                <strong>{track.title}</strong>
                {formatArtists(track)}
              </span>
              {answer && correct && <CheckIcon size={18} />}
            </button>
          );
        })}
      </div>
    </>
  );
}

function HitResult({
  quiz,
  answer,
  artRef,
}: {
  quiz: Quiz;
  answer?: string;
  artRef?: Ref<HTMLDivElement>;
}) {
  const t = useT();
  const { hit, winners } = quiz;
  const others = winners.filter(({ track }) => track.id !== hit.track.id);
  return (
    <div className={answer ? "year-result year-expanded" : "year-result"} role="status">
      <p className="year-label">
        {answer && t(answer === hit.track.id ? "year.right" : "year.wrong") + " "}
        {t(others.length ? "year.winners" : "year.song")}
      </p>
      <Sleeve track={hit.track} artRef={artRef} />
      <strong>{t("recap.plays", { count: hit.plays })}</strong>
      {others.length > 0 && (
        <p>{t("year.tied", { songs: others.map(({ track }) => track.title).join(" · ") })}</p>
      )}
    </div>
  );
}

function Sleeve({ track, artRef }: { track: Track; artRef?: Ref<HTMLDivElement> }) {
  return (
    <>
      <div className="year-sleeve" ref={artRef}>
        <TrackCover track={track} variant="full" />
      </div>
      <div>
        <h2>{track.title}</h2>
        <p>{formatArtists(track)}</p>
      </div>
    </>
  );
}

function Ranking({ songs }: { songs: YearSong[] }) {
  const t = useT();
  return (
    <ol className="year-ranking">
      {songs.map(({ track, plays }, i) => (
        <li key={track.id} style={{ animationDelay: `${i * 0.23}s` }}>
          <b>{songs.findIndex((song) => song.plays === plays) + 1}</b>
          <TrackCover track={track} size="13cqw" />
          <div>
            <strong>{track.title}</strong>
            <p>{t("recap.plays", { count: plays })}</p>
          </div>
        </li>
      ))}
    </ol>
  );
}

function Calendar({ data }: { data: YearStory }) {
  const peak = Math.max(...data.daySeconds);
  const offset = (new Date(data.fromDate + "T12:00:00").getDay() + 6) % 7;
  const weeks = Math.ceil((offset + data.daySeconds.length) / 7);
  return (
    <div
      className="year-calendar"
      aria-hidden
      style={{ gridTemplateColumns: `repeat(${weeks},1fr)` }}
    >
      {data.daySeconds.map((seconds, i) => (
        <i
          key={i}
          style={{
            gridColumn: Math.floor((i + offset) / 7) + 1,
            gridRow: ((i + offset) % 7) + 1,
            background: seconds === peak ? "#ffa45e" : undefined,
            opacity: 0.12 + 0.88 * intensity(seconds, peak),
            animationDelay: `${(i / data.daySeconds.length) * 1.6}s`,
          }}
        />
      ))}
    </div>
  );
}

function Finale({
  data,
  hit,
  period,
  mix,
  tracks,
}: {
  data: YearStory;
  hit: Track;
  period: string;
  mix?: Mix;
  tracks: Track[];
}) {
  const t = useT();
  const format = useFormat();
  const duration = format.totalDuration(data.listenedSeconds);
  const title = t("year.intro", { year: String(data.year) });
  const { playSet, isCurrentCollection, isPlaying } = useCollectionPlayback(
    mix && { kind: "playlist", id: mix.id },
  );
  const playing = isPlaying && isCurrentCollection(tracks);
  const facts = useMemo(
    () =>
      [
        [t("year.song"), hit.title],
        [t("year.artist"), data.topArtists[0]?.artist.name],
        [t("recap.summary.genre"), data.topGenres[0] && genreName(data.topGenres[0])],
      ].filter((f): f is [string, string] => !!f[1]),
    [data, hit, t],
  );
  return (
    <>
      <h2>{title}</h2>
      <p className="year-label">{duration}</p>
      <dl className="recap-summary">
        {facts.map(([label, value]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
      {mix && (
        <PrefetchLink cachedPage className="year-mix" href={`/playlists/${mix.id}`}>
          <Cover playlistId={mix.id} hasCover={mix.hasCover} size={56} name={title} />
          <span>
            <strong>{t("year.playlist", { year: String(mix.year) })}</strong>
            {t("year.open")}
          </span>
          <ArrowUpRightIcon size={20} />
        </PrefetchLink>
      )}
      <div className="recap-summary-actions">
        {tracks.length > 0 && (
          <button className="recap-action" type="button" onClick={() => playSet(tracks)}>
            {playing ? <PauseIcon size={17} /> : <PlayIcon size={17} fill="currentColor" />}
            {t(playing ? "action.pause" : "recap.summary.play")}
          </button>
        )}
        <ShareRecap
          heading={title}
          year={data.year}
          duration={duration}
          durationLabel={t("recap.summary.time")}
          period={period}
          facts={facts}
        />
      </div>
    </>
  );
}
