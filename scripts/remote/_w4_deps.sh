set -euo pipefail
cd /home/demxdev/w4-lead
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2 PATH=/opt/demx/tools/jdk-17.0.21.1+2/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH MAVEN_OPTS='-Xmx300m'
mvn -B -o -q -f apps/server/pom.xml dependency:list -DoutputFile=/tmp/w4-deps-server.txt -DappendOutput=false -DexcludeTransitive=false
mvn -B -o -q -f agents/demx-agent/pom.xml dependency:list -DoutputFile=/tmp/w4-deps-agent.txt -DappendOutput=false -DexcludeTransitive=false
cp /tmp/w4-deps-server.txt evidence/W4/deps-server.txt; cp /tmp/w4-deps-agent.txt evidence/W4/deps-agent.txt
grep -E '^   [a-z].*:.*:jar:' /tmp/w4-deps-server.txt | wc -l; grep -E '^   [a-z].*:.*:jar:' /tmp/w4-deps-agent.txt | wc -l
head -3 /tmp/w4-deps-server.txt