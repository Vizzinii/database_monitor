#!/usr/bin/env bash
# Build the DEMX Agent offline package (W0-B rework 2026-12-18).
# Run from the repository root on a build host with JDK 17 + Maven (offline repo ok):
#   bash scripts/build_agent_package.sh [output-dir]
# Output: <output-dir>/demx-agent-0.1.0.tar.gz (default build/)
set -euo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$REPO/build}"
JAVA_HOME="${DEMX_JAVA_HOME:-${JAVA_HOME:-/opt/demx/tools/jdk-17.0.21.1+2}}"; export JAVA_HOME
MVN="${DEMX_MVN:-mvn}"
mkdir -p "$OUT"
"$MVN" -B -o -f "$REPO/agents/demx-agent/pom.xml" package
PKG="$OUT/agent-pkg"
rm -rf "$PKG"; mkdir -p "$PKG"/{bin,lib,conf}
cp "$REPO/agents/demx-agent/target/demx-agent.jar" "$PKG"/
cp "$REPO/libs/DmJdbcDriver.jar" "$PKG/lib/"
cp "$REPO/deploy/agent/"*.sh "$PKG/bin/"
cp "$REPO/deploy/agent/install.sh" "$PKG"/
cp "$REPO/deploy/agent/agent.properties.template" "$PKG/conf/"
cp "$REPO/THIRD_PARTY_NOTICES.txt" "$PKG"/
chmod 755 "$PKG/install.sh" "$PKG/bin/"*.sh
tar -czf "$OUT/demx-agent-0.1.0.tar.gz" -C "$PKG" .
echo "package: $OUT/demx-agent-0.1.0.tar.gz"
sha256sum "$OUT/demx-agent-0.1.0.tar.gz" "$PKG/demx-agent.jar"
