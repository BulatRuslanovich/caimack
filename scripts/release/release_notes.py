# SPDX-License-Identifier: AGPL-3.0-only
import argparse
from html import escape
import re
import subprocess
import sys


VERSION = re.compile(r"v(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)")
COMMIT_HEADER = re.compile(r"([a-z]+)(?:\(([^()]+)\))?(!)?:\s+(.+)")
BREAKING = re.compile(r"^BREAKING[ -]CHANGE: ", re.MULTILINE)
REVERT = re.compile(r"^This reverts commit ([0-9a-f]+)\.$", re.MULTILINE)
PULL_REQUEST = re.compile(r"Merge pull request #\d+ from .+")
SECTIONS = {
    "breaking": "⚠️ Breaking changes",
    "feat": "✨ New features",
    "fix": "🐛 Bug fixes",
    "perf": "⚡ Performance",
    "docs": "📚 Documentation",
    "refactor": "🔧 Refactoring",
    "maintenance": "🛠️ Maintenance",
    "other": "📦 Other changes",
}
DETAILS = {"refactor", "maintenance", "other"}


def git(*args):
    return subprocess.check_output(["git", *args], encoding="utf-8", errors="replace")


def version(tag):
    match = VERSION.fullmatch(tag)
    return tuple(map(int, match.groups())) if match else None


def markdown(text):
    return re.sub(r"([\\`*_\[\]])", r"\\\1", escape(text, quote=False))


def release_commits(history, revision):
    log = git("log", "--topo-order", "--no-show-signature", "--encoding=UTF-8",
              "-z", "--format=%H%x00%P%x00%s%x00%b", history, "--")
    fields = iter(log.split("\0")[:-1])
    # Topological order visits every child before its parents. Follow only the
    # first parent of a summarized PR: conflict resolution may have discarded
    # changes from the other branch. Shared ancestors still appear on mainline.
    pending = {revision}
    for oid, parents, subject, body in zip(fields, fields, fields, fields, strict=True):
        if oid not in pending:
            continue
        pending.remove(oid)
        parents = parents.split()
        if len(parents) > 1:
            title = body.partition("\n")[0].strip()
            if PULL_REQUEST.fullmatch(subject) and COMMIT_HEADER.fullmatch(title):
                subject = title
                parents = parents[:1]
            elif not COMMIT_HEADER.fullmatch(subject):
                pending.update(parents)
                continue
        pending.update(parents)
        yield oid, (subject, body)


def release_notes(ref, repository):
    if git("rev-parse", "--is-shallow-repository").strip() == "true":
        raise ValueError("Release notes require the full Git history and tags.")

    target = version(ref)
    source = f"refs/tags/{ref}" if target is not None else ref
    revision = git("rev-parse", "--verify", "--end-of-options", f"{source}^{{commit}}").strip()
    tags = git("tag", "--merged", revision, "--sort=-version:refname").splitlines()
    base = next((
        tag for tag in tags
        if (number := version(tag)) is not None and (target is None or number < target)
    ), None)
    history = f"refs/tags/{base}..{revision}" if base else revision

    url = f"https://github.com/{repository}"
    commits = dict(release_commits(history, revision))
    reverted = set()
    sections = {key: [] for key in SECTIONS}

    for oid, (subject, body) in commits.items():
        if oid in reverted:
            continue
        # A change reverted within this release never shipped. A revert of an
        # older change still appears in the notes for this release.
        revert = REVERT.search(body)
        if revert and revert[1] in commits:
            reverted.add(revert[1])
            continue

        header = COMMIT_HEADER.fullmatch(subject)
        kind, scope, breaking, summary = header.groups() if header else ("other", None, None, subject)
        if kind == "chore" and scope == "release" and VERSION.fullmatch(summary):
            continue
        if breaking or BREAKING.search(body):
            kind = "breaking"
        elif kind in {"build", "chore", "ci", "style", "test"}:
            kind = "maintenance"

        label = f"**{markdown(scope)}** · " if scope else ""
        link = f"[`{oid[:8]}`]({url}/commit/{oid})"
        sections.get(kind, sections["other"]).append(f"- {label}{markdown(summary)} {link}")

    total = sum(map(len, sections.values()))
    blocks = []
    if total:
        count = "1 change" if total == 1 else f"{total} changes"
        blocks.append(f"**{count}**" + (f" since `{base}`" if base else ""))
        for key, title in SECTIONS.items():
            entries = sections[key]
            if not entries:
                continue
            heading = f"{title} ({len(entries)})"
            items = "\n".join(entries)
            if key in DETAILS and len(blocks) > 1:
                blocks.append(f"<details>\n<summary><strong>{heading}</strong></summary>\n\n{items}\n\n</details>")
            else:
                blocks.append(f"## {heading}\n\n{items}")
    else:
        blocks.append("No changes to list for this release.")

    end = ref if target is not None else revision
    if base:
        blocks.append(f"[Full changelog]({url}/compare/{base}...{end})")
    else:
        blocks.append(f"[Commit history]({url}/commits/{end})")
    return "\n\n".join(blocks)


def main():
    parser = argparse.ArgumentParser(description="Generate Markdown release notes from Git history.")
    parser.add_argument("ref", help="Release tag or a Git reference such as HEAD to preview")
    parser.add_argument("--repository", required=True, help="GitHub owner/repository for changelog links")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", args.repository):
        parser.error("--repository must have the form owner/repository")
    try:
        sys.stdout.reconfigure(encoding="utf-8")
        print(release_notes(args.ref, args.repository))
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    except subprocess.CalledProcessError:
        parser.exit(1, f"Could not read Git history for {args.ref}.\n")


if __name__ == "__main__":
    main()
