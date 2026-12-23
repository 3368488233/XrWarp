#!/usr/bin/env bash
# 校验 README.md / VERIFICATION.md 中反引号包裹的仓库内相对路径与 git show 历史日志引用。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
python3 - <<'PY'
import pathlib, re, subprocess, sys

DOCS = ("README.md", "VERIFICATION.md")
REPO_PREFIXES = ("verification/", "src/", "third_party/", ".mvn/", ".github/")
LINE_SUFFIX = re.compile(r":\d+(?:-\d+)?$")
GIT_SHOW = re.compile(r"^git show ([0-9a-fA-F]{7,40}):(.+)$")
tree_cache = {}

def git_tree(commit):
    if commit not in tree_cache:
        result = subprocess.run(["git", "ls-tree", "-r", "--name-only", commit],
                                capture_output=True, text=True)
        if result.returncode != 0:
            tree_cache[commit] = None
        else:
            tree_cache[commit] = set(result.stdout.splitlines())
    return tree_cache[commit]

def git_path_exists(commit, path):
    return subprocess.run(["git", "cat-file", "-e", f"{commit}:{path.rstrip('/')}"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0

failed = []
checked = 0
for doc in DOCS:
    text = pathlib.Path(doc).read_text(encoding="utf-8")
    for lineno, line in enumerate(text.splitlines(), 1):
        for code in re.findall(r"`([^`\n]+)`", line):
            match = GIT_SHOW.match(code)
            if match:
                checked += 1
                commit, path = match.groups()
                if "*" in path:
                    files = git_tree(commit)
                    prefix = path.split("*", 1)[0]
                    if files is None or not any(item.startswith(prefix) for item in files):
                        failed.append(f"{doc}:{lineno}: {code}")
                elif not git_path_exists(commit, path):
                    failed.append(f"{doc}:{lineno}: {code}")
                continue
            if not code.startswith(REPO_PREFIXES):
                continue
            path = LINE_SUFFIX.sub("", code)
            if any(ch in path for ch in "<>*{}$ "):
                continue
            checked += 1
            if not pathlib.Path(path).exists():
                failed.append(f"{doc}:{lineno}: {code}")

if failed:
    print("发现失效相对路径：", file=sys.stderr)
    for item in failed:
        print("  " + item, file=sys.stderr)
    sys.exit(1)
print(f"无失效相对路径：{ '、'.join(DOCS) }（已校验 {checked} 个引用）")
PY
