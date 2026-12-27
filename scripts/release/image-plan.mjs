// SPDX-License-Identifier: AGPL-3.0-only
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { appendFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

const mert = ["mert/Dockerfile", "mert/.dockerignore", "mert/mert_model.py", "mert/serve_mert.py"];
const inputs = {
  backend: ["backend", "db/migrations"],
  frontend: ["frontend"],
  mert,
  "mert-rocm": mert,
};

function git(root, ...args) {
  return execFileSync("git", ["-c", `safe.directory=${root.replaceAll("\\", "/")}`, ...args], {
    cwd: root,
    maxBuffer: 32 * 1024 * 1024,
  });
}

export function fingerprint(root, component, ref) {
  if (!Object.hasOwn(inputs, component)) throw new Error(`Unknown image: ${component}`);
  // The API and Web embed their versions, so manifest changes must invalidate both images.
  const tree = git(root, "ls-tree", "-r", "-z", ref, "--", ...inputs[component],
    ".github/workflows/images.yml", "scripts/release/image-plan.mjs");
  return createHash("sha256").update(tree).digest("hex");
}

function version(tag) {
  const match = /^v(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?$/.exec(tag);
  return match?.slice(1).map(Number);
}

function earlier(a, b) {
  for (let i = 0; i < 3; i++) {
    if (a[i] !== b[i]) return a[i] < b[i];
  }
  return false;
}

export function planImage(root, component, releaseTag) {
  if (!Object.hasOwn(inputs, component)) throw new Error(`Unknown image: ${component}`);
  const currentVersion = version(releaseTag);
  if (!currentVersion) throw new Error("Expected a release tag such as v1.2.3.");
  const tags = git(root, "tag", "--merged", "HEAD", "--sort=-version:refname").toString().trim().split("\n");
  // Only stable ancestor releases are a baseline, never a newer or unrelated tag.
  const base = tags.find((tag) => /^v\d+\.\d+\.\d+$/.test(tag) && earlier(version(tag), currentVersion));
  const reuse = !!base && fingerprint(root, component, base) === fingerprint(root, component, "HEAD");
  return { component, base: base ?? "", sourceTag: reuse ? base.slice(1) : "", reuse };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const plan = planImage(process.cwd(), process.argv[2], process.env.GITHUB_REF_NAME);
  console.log(`${plan.component}: ${plan.reuse ? `reuse ${plan.base}` : `build (baseline: ${plan.base || "first release"})`}`);
  if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, `source_tag=${plan.sourceTag}\n`);
}
