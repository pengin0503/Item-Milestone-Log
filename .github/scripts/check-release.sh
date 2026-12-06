#!/usr/bin/env bash
# Checks the jars for a release and writes the release notes.
#
#   check-release.sh <jar_dir> <tag or ""> <notes_file>
#
# The release composition comes from publish-manifest.json (repo root): the five
# NeoForge range jars (26.x for 26.1.2-26.3 and the four 1.21.x jars A 1.21-1.21.4,
# B1 1.21.5-1.21.8, B2 1.21.9-1.21.10, C 1.21.11) plus the Forge 1.20.1 jar
# (docs/DESIGN_1.3.0.md section 6, docs/DESIGN_1.20.1.md section 8.1). Each entry
# has its game_versions, java and loader ("neoforge" when the field is absent, for
# backward compatibility) with the matching neoforge_min / forge_min.
#
# - every versions/*/gradle.properties has the same mod_version,
# - jar_dir holds exactly the manifest's jars for that version ({version} in each
#   file name substituted): each listed jar present, no other *.jar,
# - the concrete manifest (placeholders substituted) is written to
#   <jar_dir>/publish-manifest.json so the release ships it,
# - every game version in that manifest has a docs/updates.json top-level section
#   and both <mc>-latest / <mc>-recommended promos (the new version entry itself is
#   added after the stores are published),
# - the tag (if given) is v<mod_version>,
# - CHANGELOG.md has a "## <mod_version>" section; it goes into the notes, followed
#   by a table of the files built from the manifest.
set -euo pipefail

DIR="$1"
TAG="$2"
NOTES="$3"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
# Every version project that ships in this release. 1.20.1-forge has its own
# ForgeGradle build but shares the same mod_version as the NeoForge projects
# (docs/DESIGN_1.20.1.md section 8.3).
MC_VERSIONS=(1.21.1 26.1.2 26.2 26.3 1.20.1-forge 26.3-fabric)

prop() { grep -E "^$2=" "$ROOT/versions/$1/gradle.properties" | cut -d= -f2-; }

status=0
pass() { echo "  PASS  $1"; }
fail() { echo "  FAIL  $1"; status=1; }

VERSION="$(prop "${MC_VERSIONS[0]}" mod_version)"
echo "Release $VERSION${TAG:+ (tag $TAG)}"

for mc in "${MC_VERSIONS[@]}"; do
  v="$(prop "$mc" mod_version)"
  if [ "$v" = "$VERSION" ]; then pass "$mc: mod_version $v"; else fail "$mc: mod_version is $v, not $VERSION"; fi
done

# The manifest: substitute {version} in every file name, then the jars in DIR must
# be exactly that set.
MANIFEST="$ROOT/publish-manifest.json"
if [ ! -f "$MANIFEST" ]; then
  echo "  FAIL  $MANIFEST is missing"
  exit 1
fi
if ! jq -e '
    (.files | type == "array" and length > 0)
    and all(.files[];
      (.file | type == "string" and length > 0)
      and (.game_versions | type == "array" and length > 0 and all(.[]; type == "string"))
      and ((.loader // "neoforge") as $loader
           | if $loader == "neoforge" then (.neoforge_min | type == "string" and length > 0)
             elif $loader == "forge" then (.forge_min | type == "string" and length > 0)
             elif $loader == "fabric" then (.fabric_loader_min | type == "string" and length > 0)
             else false end)
      and (.java | type == "number"))
  ' "$MANIFEST" > /dev/null 2>&1; then
  echo "  FAIL  $MANIFEST is not valid JSON or does not match the expected shape"
  echo "        ({\"files\": [{\"file\", \"game_versions\": [...], \"loader\","
  echo "          \"neoforge_min\", \"forge_min\" or \"fabric_loader_min\", \"java\"}, ...]})"
  exit 1
fi
CONCRETE="$(jq --arg v "$VERSION" '.files |= map(.file |= gsub("\\{version\\}"; $v))' "$MANIFEST")"
mapfile -t expected < <(jq -r '.files[].file' <<< "$CONCRETE")
pass "publish-manifest.json lists ${#expected[@]} jars"

# docs/updates.json drives the in-game update checker, which looks up the
# Minecraft version and then the mod version. Every game version in the release
# must therefore have a top-level section and both promos entries (In-Game Version
# Checker / Forge VersionChecker). The new version's entry itself is added after the
# stores are published (docs/FEATURE_SPEC_1.1.0.md section 4.1), so it is not required
# at tag time.
UPDATES="$ROOT/docs/updates.json"
if [ ! -f "$UPDATES" ]; then
  fail "docs/updates.json is missing"
elif ! jq -e . "$UPDATES" > /dev/null 2>&1; then
  fail "docs/updates.json is not valid JSON"
else
  mapfile -t release_mcs < <(jq -r '.files[].game_versions[]' <<< "$CONCRETE" | sort -u)
  for mc in "${release_mcs[@]}"; do
    if ! jq -e --arg mc "$mc" 'has($mc)' "$UPDATES" > /dev/null 2>&1; then
      fail "docs/updates.json has no top-level \"$mc\" section"
      continue
    fi
    promos_ok=1
    for channel in latest recommended; do
      if ! jq -e --arg k "$mc-$channel" '.promos | has($k)' "$UPDATES" > /dev/null 2>&1; then
        fail "docs/updates.json promos is missing \"$mc-$channel\""
        promos_ok=0
      fi
    done
    if [ "$promos_ok" -eq 1 ]; then
      pass "docs/updates.json has $mc and both promos (latest, recommended)"
    fi
  done
fi

for f in "${expected[@]}"; do
  if [ -f "$DIR/$f" ]; then pass "$f"; else fail "missing $f"; fi
done

shopt -s nullglob
jars=("$DIR"/*.jar)
shopt -u nullglob
extras=()
for jar in "${jars[@]}"; do
  base="$(basename "$jar")"
  known=0
  for f in "${expected[@]}"; do
    if [ "$base" = "$f" ]; then known=1; break; fi
  done
  [ "$known" -eq 1 ] || extras+=("$base")
done
if [ "${#extras[@]}" -eq 0 ]; then
  pass "${#jars[@]} jars, nothing else"
else
  fail "jars in $DIR not in publish-manifest.json: ${extras[*]}"
fi

mkdir -p "$DIR"
printf '%s\n' "$CONCRETE" > "$DIR/publish-manifest.json"
pass "wrote the concrete manifest to $DIR/publish-manifest.json"

if [ -n "$TAG" ]; then
  if [ "$TAG" = "v$VERSION" ]; then pass "tag $TAG matches mod_version"; else fail "tag $TAG does not match mod_version $VERSION (expected v$VERSION)"; fi
fi

mkdir -p "$(dirname "$NOTES")"
# The lines after "## <version>" (a heading may add text after the version) up to the next "## ".
awk -v v="$VERSION" '
  /^## / { if (found) exit; if ($2 == v) { found = 1; next } }
  found && !started && /^[[:space:]]*$/ { next }
  found { started = 1; print }
' "$ROOT/CHANGELOG.md" > "$NOTES"
if grep -q '[^[:space:]]' "$NOTES"; then
  pass "CHANGELOG.md has a section for $VERSION"
else
  fail "CHANGELOG.md has no '## $VERSION' section"
fi

{
  echo
  echo "### Files"
  echo
  echo "Each jar loads on the Minecraft versions in its row."
  echo
  # A NeoForge-only manifest keeps the historic table byte-for-byte (the loader
  # column would be constant); a mixed manifest adds it so the Forge 1.20.1 row
  # names Forge and forge_min instead of NeoForge and neoforge_min.
  if jq -e 'all(.files[]; (.loader // "neoforge") == "neoforge")' <<< "$CONCRETE" > /dev/null; then
    echo "| Minecraft | File | NeoForge | Java |"
    echo "|---|---|---|---|"
    # Minecraft label: first–last of game_versions when more than one (en dash, as in
    # CHANGELOG.md), else the single version.
    jq -r '.files[]
      | (if (.game_versions | length) > 1
           then "\(.game_versions[0])–\(.game_versions[-1])"
           else .game_versions[0] end) as $mc
      | "| \($mc) | `\(.file)` | \(.neoforge_min) or newer | \(.java) |"' <<< "$CONCRETE"
  else
    echo "| Minecraft | File | Loader | Java |"
    echo "|---|---|---|---|"
    jq -r '.files[]
      | (if (.game_versions | length) > 1
           then "\(.game_versions[0])–\(.game_versions[-1])"
           else .game_versions[0] end) as $mc
      | (if (.loader // "neoforge") == "forge"
           then "Forge \(.forge_min) or newer"
           elif (.loader // "neoforge") == "fabric"
           then "Fabric Loader \(.fabric_loader_min) or newer"
           else "NeoForge \(.neoforge_min) or newer" end) as $loader
      | "| \($mc) | `\(.file)` | \($loader) | \(.java) |"' <<< "$CONCRETE"
  fi
} >> "$NOTES"

echo "Release notes (${NOTES}):"
sed 's/^/    /' "$NOTES"
exit $status
