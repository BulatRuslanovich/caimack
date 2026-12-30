# SPDX-License-Identifier: AGPL-3.0-only

"""Check local references that MkDocs cannot see in Markdown source."""

import json
import re
from html.parser import HTMLParser
from urllib.parse import unquote, urljoin, urlsplit
from xml.etree import ElementTree


class Page(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.links = set()
        self.ids = set()
        self.canonical = None
        self.feed(path.read_text(encoding="utf-8"))
        self.close()

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if identifier := attributes.get("id"):
            self.ids.add(identifier)
        if tag == "link" and attributes.get("rel") == "canonical":
            self.canonical = attributes["href"]
        for key in ("href", "src", "data-index", "data-cover", "data-wave", "data-audio", "data-screen"):
            if value := attributes.get(key):
                self.links.add(value)


def check_links(root):
    pages = {path: Page(path) for path in root.rglob("*.html")}
    base = pages[root / "index.html"].canonical
    if not base or not base.endswith("/"):
        raise SystemExit("The landing page needs a canonical URL ending in /")
    references = {path: page.links for path, page in pages.items()}
    for path in root.rglob("*.css"):
        # Match the outer URL only, including for embedded SVGs with filters.
        css = path.read_text(encoding="utf-8")
        references[path] = [
            quoted or plain
            for _, quoted, plain in re.findall(r"""url\((?:(['"])(.*?)\1|([^)]*))\)""", css)
        ]

    index = root / "docs/search/search_index.json"
    documents = json.loads(index.read_text(encoding="utf-8"))["docs"]
    references[index] = ["../" + item["location"] for item in documents]

    anchors = {path: page.ids for path, page in pages.items()}
    errors = set()
    for path, links in references.items():
        relative = path.relative_to(root).as_posix()
        for link in links:
            url = urljoin(base + relative, link)
            if not url.startswith(base):
                if not urlsplit(link).netloc and not urlsplit(link).scheme:
                    errors.add(f"{relative} -> {link}")
                continue
            target = urlsplit(url[len(base):])
            file = root / unquote(target.path)
            if file.is_dir():
                file /= "index.html"
            if not file.is_file():
                errors.add(f"{relative} -> {link}")
            elif target.fragment:
                if file.suffix == ".svg" and file not in anchors:
                    anchors[file] = {node.get("id") for node in ElementTree.parse(file).iter()}
                if file in anchors and unquote(target.fragment) not in anchors[file]:
                    errors.add(f"{relative} -> {link}")

    if errors:
        raise SystemExit("Broken local links\n" + "\n".join(sorted(errors)))
    print(f"Checked local links on {len(pages)} pages and {len(documents)} search entries.")
