set -euo pipefail
cd "$REPO"
mkdir -p artifacts
flock -w 900 /tmp/demx-w4-build.lock mvn -B -o -q -f apps/server/pom.xml -DskipTests package > /tmp/w4-lead-pkg-server.log 2>&1 || { tail -30 /tmp/w4-lead-pkg-server.log; exit 1; }
cp apps/server/target/southgrid-dem-server.jar artifacts/southgrid-dem-server.jar
flock -w 900 /tmp/demx-w4-build.lock mvn -B -o -q -f agents/demx-agent/pom.xml -DskipTests package > /tmp/w4-lead-pkg-agent.log 2>&1 || { tail -30 /tmp/w4-lead-pkg-agent.log; exit 1; }
cp agents/demx-agent/target/demx-agent.jar artifacts/demx-agent.jar
ls -l artifacts | tail -5
sha256sum artifacts/*.jar
unzip -l artifacts/southgrid-dem-server.jar | grep -E 'static/index.html|V020|V016' | head -5