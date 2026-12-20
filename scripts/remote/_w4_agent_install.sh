set -euo pipefail
cd /home/demxdev/w4-lead
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH
bash scripts/build_agent_package.sh /home/demxdev/w4-lead/build 2>&1 | tail -4
R=/home/demxdev/w4-fresh; S=/home/demxdev/w4-secrets
rm -rf $R/artifacts/agent; mkdir -p $R/artifacts/agent; tar xzf build/demx-agent-0.1.0.tar.gz -C $R/artifacts/agent
ls $R/artifacts/agent/bin | tr '\n' ' '; echo
bash $R/artifacts/agent/install.sh --server-url http://127.0.0.1:18087 --enroll-key "$(cat $S/enroll.key)" --install-dir $R/agent 2>&1 | tail -5
bash $R/agent/bin/start.sh 2>&1 | tail -3
sleep 6
tail -8 $R/agent/logs/agent.log | cut -c1-240
echo '--- api check'; curl -sS -o /dev/null -w 'login page %{http_code}\n' http://127.0.0.1:18087/login