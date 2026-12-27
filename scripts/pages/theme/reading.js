// SPDX-License-Identifier: AGPL-3.0-only

const ru = document.documentElement.lang === "ru";
const directory = document.querySelector(".directory");
const wideScreen = matchMedia("(min-width: 62rem)");
directory.open = wideScreen.matches;
wideScreen.addEventListener("change", () => {
  directory.open = wideScreen.matches;
});

for (const table of document.querySelectorAll("article table")) {
  const headers = [...table.querySelectorAll("thead th")];
  if (!headers.length) continue;
  table.classList.add("stacked");
  for (const cell of table.querySelectorAll("tbody td")) {
    cell.dataset.heading = headers[cell.cellIndex].textContent;
  }
}

for (const pre of document.querySelectorAll("article pre")) {
  const code = pre.querySelector("code");
  if (!code || code.classList.contains("language-text")) continue;
  const container = document.createElement("div");
  container.className = "code-block";
  const bar = document.createElement("div");
  bar.className = "code-bar";
  const language = code.className.replace("language-", "");
  bar.textContent = language || (ru ? "Терминал" : "Terminal");
  const button = document.querySelector("#copy-control").content.firstElementChild.cloneNode(true);
  const label = button.querySelector("span");
  const initial = label.textContent;
  let reset;
  button.addEventListener("click", async () => {
    const copied = await copyCode(code);
    label.textContent = copied ? button.dataset.done : button.dataset.error;
    clearTimeout(reset);
    reset = setTimeout(() => {
      label.textContent = initial;
    }, 2500);
  });
  bar.append(button);
  pre.replaceWith(container);
  container.append(bar, pre);
}

const outline = [...document.querySelectorAll("aside .contents a")];
if (outline.length) {
  const headings = outline.map((a) => document.getElementById(decodeURIComponent(a.hash.slice(1))));
  let current;
  function showSection() {
    const edge = document.querySelector(".masthead").offsetHeight + 60;
    const atBottom = innerHeight + scrollY >= document.documentElement.scrollHeight - 2;
    const index = atBottom
      ? headings.length - 1
      : headings.findLastIndex((h) => h.getBoundingClientRect().top <= edge);
    if (current === outline[index]) return;
    current?.removeAttribute("aria-current");
    current = outline[index];
    current?.setAttribute("aria-current", "location");
  }
  showSection();
  window.addEventListener("scroll", showSection, { passive: true });
  window.addEventListener("resize", showSection);
}

const panel = document.querySelector(".search-panel");
const trigger = document.querySelector(".open-search");
const form = document.querySelector(".search-form");
const input = form.elements.q;
const statusLine = document.querySelector(".search-status");
const results = document.querySelector(".results");
const indexURL = new URL(results.dataset.index, location.href);
const normalize = (text) => text.toLowerCase().replaceAll("ё", "е");
let entries;

async function loadIndex() {
  const response = await fetch(indexURL);
  if (!response.ok) throw new Error(response.statusText);
  const articles = new Map();
  const sections = [];
  for (const { location, title, text } of await response.json()) {
    const [page, hash] = location.split("#");
    if (!hash) articles.set(page, title);
    const guide = articles.get(page);
    const heading = hash && title !== guide ? guide + " · " + title : title;
    const body = text.replace(/\s+([.,!?])/g, "$1");
    sections.push({
      page,
      hash,
      text: body,
      heading,
      title: normalize(title),
      body: normalize(body),
      url: new URL("../" + location, indexURL),
    });
  }
  return sections;
}

// Search from a word boundary so "карта" doesn't match "видеокарта".
// Accept common Russian noun endings while keeping paths and code literal.
function searchTerms(query) {
  const phrase = query
    .replace(/^(?:как|где|какой|how (?:to|do i)|where is)\s+/u, "")
    .replace(/\?$/, "");
  const terms = (phrase || query).split(/\s+/);
  if (!ru) return terms;
  return terms.map((term) =>
    /^[а-я]{5,}$/u.test(term)
      ? term.replace(/(ами|ями|ка|ку|ки|ии|ия|ию|ие|[аяуюыеиь])$/u, "")
      : term,
  );
}

function position(text, word) {
  let index = text.indexOf(word);
  while (index > 0 && /[\p{L}\p{N}]/u.test(text[index - 1])) {
    index = text.indexOf(word, index + 1);
  }
  return index;
}

// A guide title wins over a passing mention in another guide. For specific
// questions, link straight to the strongest matching section of each guide.
function findMatches(sections, query, words) {
  const matches = new Map();
  for (const item of sections) {
    let score = 0;
    for (const word of words) {
      if (position(item.title, word) >= 0) score += item.hash ? 12 : 20;
      else if (position(item.body, word) >= 0) score += item.hash ? 3 : 1;
      else {
        score = 0;
        break;
      }
    }
    if (!score) continue;
    if (item.title === query) score += 24;
    if (item.title.includes(query)) score += 4;
    if (item.body.includes(query)) score += 1;
    if (score > (matches.get(item.page)?.score || 0)) matches.set(item.page, { item, score });
  }
  return [...matches.values()].sort((a, b) => b.score - a.score).map((match) => match.item);
}

function showMatch(item, words) {
  const link = document.createElement("a");
  link.href = item.url;
  const heading = document.createElement("strong");
  heading.textContent = item.heading;
  const snippet = document.createElement("p");
  const word = words.find((w) => position(item.body, w) >= 0);
  const hit = word ? position(item.body, word) : 0;
  let start = Math.max(0, hit - 48);
  if (start) start = item.text.lastIndexOf(" ", start) + 1;
  const text = item.text.slice(start, start + 150);
  if (start) snippet.append("…");
  if (word) {
    const mark = document.createElement("mark");
    const length = item.text.slice(hit).match(/^[\p{L}\p{N}]+/u)?.[0].length || 0;
    const end = hit + Math.max(word.length, length);
    mark.textContent = item.text.slice(hit, end);
    snippet.append(text.slice(0, hit - start), mark, text.slice(end - start));
  } else {
    snippet.append(text);
  }
  if (start + text.length < item.text.length) snippet.append("…");
  link.append(heading, snippet);
  return link;
}

async function searchDocs() {
  const query = normalize(input.value.trim());
  results.replaceChildren();
  if (!query) {
    statusLine.textContent = ru
      ? "Попробуй «карта», «офлайн» или «MERT»"
      : "Try “map”, “offline” or “MERT”";
    return;
  }
  statusLine.textContent = ru ? "Ищу…" : "Searching…";
  try {
    entries ??= loadIndex();
    const sections = await entries;
    if (normalize(input.value.trim()) !== query) return;
    const words = searchTerms(query);
    const matches = findMatches(sections, query, words);
    statusLine.textContent = matches.length
      ? (ru ? "Найдено руководств — " : "Guides found — ") + matches.length
      : ru
        ? "Совпадений нет. Попробуй другое слово."
        : "No results. Try a different term.";
    results.replaceChildren(...matches.map((match) => showMatch(match, words)));
  } catch {
    entries = undefined;
    statusLine.textContent = ru
      ? "Поиск недоступен. Выбери руководство в меню."
      : "Search is unavailable. Choose a guide in the menu.";
  }
}

function openSearch() {
  if (panel && !panel.open) panel.showModal();
  input.focus();
  input.select();
  searchDocs();
}

if (panel && panel.showModal) {
  trigger.addEventListener("click", (event) => {
    if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    openSearch();
  });
  panel.querySelector(".dismiss").addEventListener("click", () => panel.close());
  panel.addEventListener("click", (event) => {
    if (event.target.closest(".results a") || event.target === panel) panel.close();
  });
} else if (!panel) {
  input.value = new URLSearchParams(location.search).get("q") || "";
  searchDocs();
}

input.addEventListener("input", searchDocs);
form.addEventListener("submit", async (event) => {
  if (!panel) return;
  event.preventDefault();
  const query = input.value;
  if (!results.childElementCount) await searchDocs();
  if (panel.open && input.value === query) results.querySelector("a")?.click();
});
document.addEventListener("keydown", (event) => {
  if (
    event.defaultPrevented ||
    event.isComposing ||
    event.altKey ||
    document.querySelector(".lightbox[open]")
  )
    return;
  const key = event.key;
  if (key === "Escape" && panel?.open) {
    // A native search input otherwise consumes the first Escape to clear its text.
    event.preventDefault();
    panel.close();
  } else if (
    (key === "/" && event.target !== input && !event.ctrlKey && !event.metaKey) ||
    (key.toLowerCase() === "k" && (event.ctrlKey || event.metaKey))
  ) {
    if (panel && !panel.showModal) return;
    event.preventDefault();
    openSearch();
  } else if (key === "ArrowDown" || key === "ArrowUp") {
    const target = event.target;
    if (target !== input && !results.contains(target)) return;
    event.preventDefault();
    const next =
      target === input
        ? key === "ArrowDown"
          ? results.firstElementChild
          : results.lastElementChild
        : key === "ArrowDown"
          ? target.nextElementSibling
          : target.previousElementSibling;
    (next || input).focus();
  }
});
