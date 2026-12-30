#!/usr/bin/env bash
# Builds the Convex commit that Covia pins and installs it in the local Maven
# repository, for as long as the root pom.xml names an unreleased Convex
# (convex.version ends in -SNAPSHOT). Convex publishes no snapshots, so nothing
# else provides it. With a released Convex this does nothing.
#
# Run from anywhere. Arguments go to Maven, e.g. -Dmaven.repo.local=<directory>.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
property() { sed -n "s:.*<$1>\(.*\)</$1>.*:\1:p" "$root/pom.xml" | head -1; }

version="$(property convex.version)"
commit="$(property convex.commit)"

if [[ "$version" != *-SNAPSHOT ]]; then
	echo "Convex $version is released: nothing to build"
	exit 0
fi
if [[ ! "$commit" =~ ^[0-9a-f]{40}$ ]]; then
	echo "pom.xml: convex.commit must be the full commit that provides Convex $version" >&2
	exit 1
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

git init -q "$work"
git -C "$work" remote add origin https://github.com/Convex-Dev/convex.git
git -C "$work" fetch -q --depth 1 origin "$commit"
git -C "$work" checkout -q FETCH_HEAD

built="$(sed -n '/<parent>/,/<\/parent>/d; s:.*<version>\(.*\)</version>.*:\1:p' "$work/pom.xml" | head -1)"
if [[ "$built" != "$version" ]]; then
	echo "pom.xml names Convex $version, but commit $commit is $built" >&2
	exit 1
fi

# The Convex modules Covia uses. Their tests are Convex's to run. Named by
# artifactId (":"), because Maven matches a directory by its path, which fails
# where Windows gives the temporary folder a shortened name such as RUNNER~1.
echo "Building Convex $version at $commit"
mvn -B -ntp -T 1C -f "$work/pom.xml" "$@" install -DskipTests -DskipITs \
	-pl :convex-dlfs,:convex-restapi,:convex-java,:convex-p2p,:convex-social,:convex-db -am
