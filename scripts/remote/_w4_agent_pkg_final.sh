set -euo pipefail
cd /home/demxdev/w4-lead
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH
export MAVEN_OPTS='-Xmx300m -XX:MaxMetaspaceSize=160m'
bash scripts/build_agent_package.sh /home/demxdev/w4-lead/build 2>&1 | tail -4
mkdir -p /home/demxdev/w4-lead/release-final
cp build/demx-agent-0.1.0.tar.gz /home/demxdev/w4-lead/release-final/
cp artifacts/southgrid-dem-server.jar /home/demxdev/w4-lead/release-final/
cp artifacts/demx-agent.jar /home/demxdev/w4-lead/release-final/
sha256sum /home/demxdev/w4-lead/release-final/* | tee /home/demxdev/w4-lead/release-final/SHA256SUMS.txt
ls -la /home/demxdev/w4-lead/release-final