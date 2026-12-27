// SPDX-License-Identifier: AGPL-3.0-only
import { readFileSync, writeFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

const rootUrl = new URL("../../", import.meta.url);
const root = fileURLToPath(rootUrl);
const git = (...args) => execFileSync("git", ["-c", `safe.directory=${root.replaceAll("\\", "/").replace(/\/$/, "")}`, ...args], { cwd: root, encoding: "utf8" }).trim();

try {
  const [version, flag, ...extra] = process.argv.slice(2);

  if (!/^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(version ?? "") || extra.length || (flag && flag !== "--check" && flag !== "--verify")) {
    throw new Error("Usage: node scripts/release/release.mjs X.Y.Z [--check|--verify]");
  }

  // A manual retry uses the workflow's verifier against a separate tagged checkout.
  const source = flag === "--verify" ? process.cwd() : root;
  const read = (path) => readFileSync(resolve(source, path), "utf8");
  const parts = version.split(".").map(Number);

  if (parts.some((part) => part > 99)) throw new Error("Version components must be between 0 and 99 (Android versionCode).");

  const tag = `v${version}`;

  const changes = new Map();
  for (const directory of ["frontend", "desktop"]) {
    for (const file of ["package.json", "package-lock.json"]) {
      const path = `${directory}/${file}`;
      const pkg = JSON.parse(read(path));
      const entries = file === "package.json" ? [pkg] : [pkg, pkg.packages[""]];
      if (entries.every((entry) => entry.version === version)) continue;
      for (const entry of entries) entry.version = version;
      changes.set(path, JSON.stringify(pkg, null, 2) + "\n");
    }
  }
  const manifest = read("backend/Cargo.toml");

  if (!/\[workspace.package\]\r?\nversion = "[^"]+"/.test(manifest)) throw new Error("Workspace version not found.");

  changes.set("backend/Cargo.toml", manifest.replace(/(\[workspace.package\]\r?\nversion = ")[^"]+/, `$1${version}`));

  let localPackages = 0;
  const cargoLock = read("backend/Cargo.lock").replace(/\[\[package\]\][\s\S]*?(?=\[\[package\]\]|$)/g, (block) => {
    if (/^source = /m.test(block)) return block;
    if (!/^version = "[^"]+"/m.test(block)) throw new Error("Missing package version in Cargo.lock.");
    localPackages++;
    return block.replace(/^(version = ")[^"]+/m, `$1${version}`);
  });

  if (!localPackages) throw new Error("No workspace packages in Cargo.lock.");

  changes.set("backend/Cargo.lock", cargoLock);
  const changed = [...changes].filter(([path, contents]) => read(path) !== contents);

  if (flag === "--verify") {
    if (changed.length) {
      const paths = changed.map(([path]) => path).join(", ");
      throw new Error(`Expected version ${version} in ${paths}.`);
    }
    console.log(`Verified ${tag} across frontend, desktop and backend.`);
    process.exit(0);
  }

  if (git("tag", "--list", tag)) throw new Error(`Tag ${tag} already exists.`);

  if (git("status", "--porcelain")) throw new Error("Working tree must be clean. Commit your changes first.");

  git("symbolic-ref", "--quiet", "HEAD");

  if (flag === "--check") {
    console.log(`Ready: release ${tag}; update ${changed.length} files, commit and create annotated tag. No files changed.`);
    process.exit(0);
  }

  for (const [path, contents] of changed) writeFileSync(new URL(path, rootUrl), contents);

  if (changed.length) {
    git("add", "--", ...changed.map(([path]) => path));
    git("commit", "-m", `chore(release): ${tag}`);
  }

  git("tag", "-a", tag, "-m", `Caimack ${version}`);
  console.log(`Created ${tag} at ${git("rev-parse", "--short", "HEAD")}.`);
  console.log(`Publish when ready: git push origin HEAD && git push origin ${tag}`);
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
