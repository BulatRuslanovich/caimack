# SPDX-License-Identifier: AGPL-3.0-only

import json
import re
import shutil
import subprocess
import sys
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit

from markdown.extensions import Extension
from markdown.treeprocessors import Treeprocessor
from mkdocs.plugins import event_priority
from mkdocs.structure.files import File


ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / "out" / "pages"
REPO = "https://github.com/BulatRuslanovich/caimack"
BRANCH = "master"
GITHUB_DOC_LINK = re.compile(rf'{re.escape(REPO)}/blob/{BRANCH}/docs/([\w/-]+)\.md(?=[#"])')
LANDING = ROOT / "landing"
SHARED_ASSETS = {
    "frontend/public/logo.svg": "logo.svg",
    "frontend/public/logo-mark.svg": "logo-mark.svg",
    "frontend/public/wordmark.svg": "wordmark.svg",
    "android/app/src/main/res/font/onest_variable.ttf": "onest_variable.ttf",
    "landing/Onest-OFL.txt": "Onest-OFL.txt",
    "landing/icons.svg": "icons.svg",
    "landing/site.js": "site.js",
    "landing/viewer.js": "viewer.js",
}


class RepositoryLinkProcessor(Treeprocessor):
    def __init__(self, md, source_dir, docs_dir):
        super().__init__(md)
        self.source_dir = source_dir
        self.docs_dir = docs_dir

    def run(self, root):
        for link in root.iter("a"):
            url = urlsplit(link.get("href", ""))
            if url.scheme or url.netloc or not url.path.startswith("../"):
                continue
            target = (self.source_dir / unquote(url.path)).resolve()
            if target.is_relative_to(self.docs_dir):
                continue
            if target.is_relative_to(ROOT) and target.exists():
                kind = "tree" if target.is_dir() else "blob"
                path = quote(target.relative_to(ROOT).as_posix())
                link.set("href", url._replace(path=f"{REPO}/{kind}/{BRANCH}/{path}").geturl())


class RepositoryLinks(Extension):
    def __init__(self, source_dir, docs_dir):
        self.source_dir = source_dir
        self.docs_dir = docs_dir

    def extendMarkdown(self, md):
        # Resolve repository links before MkDocs checks links within docs/.
        md.treeprocessors.register(
            RepositoryLinkProcessor(md, self.source_dir, self.docs_dir), "repository_links", 8
        )


def on_files(files, *, config, **kwargs):
    # Share the brand and controls without requiring a Pages build for mkdocs serve.
    for path, name in SHARED_ASSETS.items():
        files.append(File.generated(config, f"assets/{name}", abs_src_path=str(ROOT / path)))
    css = (LANDING / "site.css").read_text(encoding="utf-8")
    css = css.replace("../android/app/src/main/res/font/", "")
    files.append(File.generated(config, "assets/site.css", content=css))


def on_page_markdown(markdown, *, page, config, **kwargs):
    extensions = config.markdown_extensions
    if extensions and isinstance(extensions[-1], RepositoryLinks):
        extensions.pop()
    extensions.append(RepositoryLinks(Path(page.file.abs_src_path).parent, Path(config.docs_dir)))


@event_priority(-50)
def on_post_build(*, config, **kwargs):
    # MkDocs includes the whole page and its sections in the search index.
    # Keep one copy of each section and only fetch the active language.
    directory = Path(config.site_dir) / "search"
    index = json.loads((directory / "search_index.json").read_text(encoding="utf-8"))
    sections = {"en": [], "ru": []}
    for entry in index["docs"]:
        language = "ru" if entry["location"].startswith("ru/") else "en"
        if "#" not in entry["location"]:
            entry["text"] = entry["text"][:200]
        sections[language].append(entry)
    for language, entries in sections.items():
        (directory / f"{language}.json").write_text(
            json.dumps(entries, ensure_ascii=False, separators=(",", ":")), encoding="utf-8"
        )


def documentation_url(match):
    source = Path(match[1])
    if source.name == "README":
        return (Path("docs") / source.parent).as_posix() + "/"
    return f"docs/{source.as_posix()}.html"


def main():
    # This file is also loaded as a hook by 'mkdocs serve'. Verify the
    # complete site only when the landing pages have been assembled too.
    from check_links import check_links

    subprocess.run([sys.executable, "-m", "mkdocs", "build", "--strict"], cwd=ROOT, check=True)

    for page in LANDING.glob("**/index.html"):
        relative = page.relative_to(LANDING)
        prefix = "../" * len(relative.parent.parts)
        html = page.read_text(encoding="utf-8")
        html = html.replace("../docs/", "docs/").replace("../frontend/public/", "docs/assets/")
        for name in ("site.css", "site.js", "viewer.js", "icons.svg"):
            html = html.replace(name, f"docs/assets/{name}")
        html = GITHUB_DOC_LINK.sub(lambda match: prefix + documentation_url(match), html)
        target = SITE / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(html, encoding="utf-8")

    for filename in (
        "styles.css", "landing.js", "discovery.css", "discovery.js",
        "moonlight.mp3", "moonlight.svg", "moonlight.txt",
    ):
        shutil.copyfile(LANDING / filename, SITE / filename)
    shutil.copytree(LANDING / "demo", SITE / "demo", dirs_exist_ok=True)
    check_links(SITE)


if __name__ == "__main__":
    main()
