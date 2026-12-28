#!/usr/bin/env bash
# Rebuilds develop = GregHib/void main + every open non-draft pull request, in work/. Never pushes.
# --resolve stops at the first new conflict so it can be fixed and recorded, see README.md
set -euo pipefail

upstream=GregHib/void
trusted=" HarleyGilpin GregHib " # Everyone else's pull requests need a commit in approved-prs.txt
here=$(cd "$(dirname "$0")" && pwd)
work=$here/work

# Ignore personal git settings, recorded resolutions only match identical conflict text
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
prs=$(gh pr list -R "$upstream" --base main --state open --limit 1000 \
  --json number,author,title,isDraft --jq 'sort_by(.number)[] | select(.isDraft | not) | [.number, .author.login, .title] | @tsv')

rm -rf "$work"
git init -q -b develop "$work"
cd "$work"
git config rerere.enabled true
git config rerere.autoupdate true
git config gc.auto 0
mkdir -p "$here/rr-cache"
ln -s "$here/rr-cache" .git/rr-cache

git remote add upstream "https://github.com/$upstream.git"
refs=(main)
while IFS=$'\t' read -r number _; do
  [ -z "$number" ] || refs+=("+refs/pull/$number/head:refs/pr/$number")
done <<<"$prs"
git fetch -q --no-tags upstream "${refs[@]}"
base=$(git rev-parse refs/remotes/upstream/main)
git reset -q --hard "$base"

# Fixed name and date: the same inputs give the same commit, so an unchanged day pushes nothing
export GIT_AUTHOR_NAME="develop sync" GIT_AUTHOR_EMAIL="actions@users.noreply.github.com"
export GIT_COMMITTER_NAME=$GIT_AUTHOR_NAME GIT_COMMITTER_EMAIL=$GIT_AUTHOR_EMAIL
GIT_AUTHOR_DATE=$(git show -s --format=%cI "$base")
export GIT_AUTHOR_DATE GIT_COMMITTER_DATE=$GIT_AUTHOR_DATE

merged=0
skipped=()
while IFS=$'\t' read -r number author title; do
  [ -n "$number" ] || continue
  head=refs/pr/$number
  if [[ $trusted != *" $author "* ]]; then
    head=$(awk -v n="$number" '$1 == n { print $2 }' "$here/approved-prs.txt")
    if ! [[ $head =~ ^[0-9a-f]{40}$ ]]; then
      skipped+=("$number | $title | not approved ($author)")
      continue
    fi
    git cat-file -e "$head^{commit}" 2>/dev/null || git fetch -q --no-tags upstream "$head"
  fi
  # No "#" in the message, it would add a reference to the upstream pull request on every push
  if ! git merge -q --no-ff --no-edit -m "Merge PR $number: ${title//#/}" "$head" >/dev/null; then
    git rev-parse -q --verify MERGE_HEAD >/dev/null || { echo "Merging $number failed" >&2; exit 1; }
    files=$(git diff --name-only --diff-filter=U)
    if [ -n "$files" ]; then
      if [ "${1:-}" = --resolve ]; then
        printf 'PR %s (%s) conflicts in %s:\n%s\n' "$number" "$title" "$work" "$files"
        exit 1
      fi
      git rerere clear
      git merge --abort
      skipped+=("$number | $title | conflict: ${files//$'\n'/, }")
      continue
    fi
    git commit -q --no-edit
  fi
  merged=$((merged + 1))
  # Changes a merge needs in files which didn't conflict
  if [ -f "$here/fixups/$number.patch" ]; then
    if git apply --index "$here/fixups/$number.patch"; then
      git commit -q -m "Fix PR $number on develop"
    else
      skipped+=("$number | $title | merged, but fixups/$number.patch no longer applies")
    fi
  fi
done <<<"$prs"

{
  echo "Merged $merged pull requests onto \`${base:0:9}\`, ${#skipped[@]} need attention."
  if [ ${#skipped[@]} -gt 0 ]; then
    printf '\n| PR | Title | Reason |\n| --- | --- | --- |\n'
    printf '| %s |\n' "${skipped[@]}"
  fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
