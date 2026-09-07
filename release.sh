#!/usr/bin/env bash
#
# Cut a versioned release locally: gate on the tests, set the release version,
# commit, tag, then reopen development on the next snapshot.
#
#     ./release.sh [major|minor|patch]
#
# Nothing is pushed and nothing is published. Review the result, then push
# yourself — that push is what publishes the release. Building the tag is
# GitHub Actions' job, not this script's.
#
# Order is the failure handling: everything that can fail runs before the first
# byte is written, so a red gate leaves the worktree untouched. Run it again.

set -euo pipefail

cd "$(dirname "$0")"

# shell.nix supplies curl and the clang Mill needs to link the tests.
[ -n "${IN_NIX_SHELL:-}" ] ||
  exec nix-shell --run "$(printf '%q ' "./$(basename "$0")" "$@")"

# Pinned: a floating :2 would silently change what the gate tested.
ES_IMAGE="${ES_IMAGE:-opensearchproject/opensearch:2.19.6}"
ES_CONTAINER="elkfarm-release-es"
ES_URL="http://localhost:9200"

die() { printf '\nrelease: %s\n' "$*" >&2; exit 1; }
step() { printf '\n==> %s\n' "$*"; }
es_down() { docker rm -f "$ES_CONTAINER" >/dev/null 2>&1 || true; }
trap es_down EXIT
trap 'exit 130' INT TERM

BUMP="${1:-patch}"
case "$BUMP" in
  major | minor | patch) ;;
  *)
    printf 'usage: %s [major|minor|patch]\n' "$0" >&2
    exit 2
    ;;
esac

step "Preflight"

for cmd in git docker curl; do
  command -v "$cmd" >/dev/null || die "$cmd is not on PATH"
done

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
START="$(git rev-parse --short HEAD)"
UPSTREAM="$(git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' 2>/dev/null || true)"
# Tracked files only. ISSUES.md, result and the .claude_* directories are
# untracked, and none of them can reach the release commit.
git diff-index --quiet HEAD -- || die "tracked files are modified; commit or stash first"
git fetch --quiet --tags origin
# Nothing is pushed here, so the release commits must be the only unpushed ones:
# otherwise the manual push afterwards carries more than it looks like it does.
# A branch with no upstream has nothing to compare against; its push is yours
# to judge.
[ -z "$UPSTREAM" ] || [ "$(git rev-parse HEAD)" = "$(git rev-parse "$UPSTREAM")" ] ||
  die "$BRANCH and $UPSTREAM differ; pull or push first"

PUSH="git push origin $BRANCH"
[ -n "$UPSTREAM" ] || PUSH="git push -u origin $BRANCH"

CURRENT="$(tr -d '[:space:]' < version)"
[[ "$CURRENT" =~ ^[0-9]+\.[0-9]+\.[0-9]+-SNAPSHOT$ ]] ||
  die "version holds '$CURRENT', expected X.Y.Z-SNAPSHOT — did an earlier release stop half-way?"
RELEASE="${CURRENT%-SNAPSHOT}"
TAG="v$RELEASE"

# Mill exposes no task that reports the bumped version without also writing it,
# so predict it here and check the prediction once setNextVersion has run.
IFS=. read -r MAJOR MINOR PATCH <<< "$RELEASE"
case "$BUMP" in
  major) NEXT="$((MAJOR + 1)).0.0-SNAPSHOT" ;;
  minor) NEXT="$MAJOR.$((MINOR + 1)).0-SNAPSHOT" ;;
  patch) NEXT="$MAJOR.$MINOR.$((PATCH + 1))-SNAPSHOT" ;;
esac
# git fetch --tags above already brought every origin tag local.
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null && die "tag $TAG already exists"

printf '
  branch   %s
  version  %s -> %s
  tag      %s
  next     %s
  test on  %s
' "$BRANCH" "$CURRENT" "$RELEASE" "$TAG" "$NEXT" "$ES_IMAGE"

read -r -p "
Release $TAG? [y/N] " reply
case "$reply" in y | Y) ;; *) die "aborted" ;; esac

step "Starting $ES_IMAGE"
es_down
# MigrationSuite creates and deletes indices. Anything already on 9200 is
# probably a real cluster; refuse rather than mutate it.
! curl -fsS -m 2 "$ES_URL" >/dev/null 2>&1 ||
  die "something is already listening on $ES_URL — refusing to run MigrationSuite against it"
# Watermarks off: they judge the *host* filesystem, and past 90% used the server
# blocks index creation, which surfaces as a bare 403 from MigrationSuite.
docker run -d --name "$ES_CONTAINER" \
  -p 127.0.0.1:9200:9200 \
  -e discovery.type=single-node \
  -e DISABLE_SECURITY_PLUGIN=true \
  -e DISABLE_INSTALL_DEMO_CONFIG=true \
  -e cluster.routing.allocation.disk.threshold_enabled=false \
  -e 'OPENSEARCH_JAVA_OPTS=-Xms1g -Xmx1g' \
  "$ES_IMAGE" >/dev/null

step "Waiting for $ES_URL"
for _ in $(seq 90); do
  curl -fsS -m 2 "$ES_URL/_cluster/health?wait_for_status=yellow&timeout=1s" >/dev/null 2>&1 && break
  sleep 2
done
curl -fsS -m 2 "$ES_URL" >/dev/null 2>&1 ||
  { docker logs --tail 50 "$ES_CONTAINER" >&2; die "the search server never came up"; }

step "Tests"
# --no-daemon: `nix-shell --run` deletes its TMPDIR on exit, and a Mill daemon
# outliving it hands clang a directory that no longer exists (see shell.nix).
./mill --no-daemon test
es_down

step "version -> $RELEASE"
./mill --no-daemon setReleaseVersion
# The tag names the version, so the tagged commit must contain it. Actions
# builds from the tag alone and re-checks this before it publishes anything.
[ "$(tr -d '[:space:]' < version)" = "$RELEASE" ] ||
  die "setReleaseVersion wrote '$(tr -d '[:space:]' < version)', expected $RELEASE"
git commit -m "Setting release version to $RELEASE" version
git tag -a "$TAG" -m "elkfarm $RELEASE"

step "version -> $NEXT"
./mill --no-daemon setNextVersion --bump "$BUMP"
[ "$(tr -d '[:space:]' < version)" = "$NEXT" ] ||
  die "setNextVersion wrote '$(tr -d '[:space:]' < version)', expected $NEXT"
git commit -m "Setting next version to $NEXT" version

step "Ready: $TAG"
printf '
  Not pushed. To publish:

      %s
      git push origin %s

  To discard:

      git tag -d %s
      git reset --hard %s
' "$PUSH" "$TAG" "$TAG" "$START"
