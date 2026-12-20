set -euo pipefail
cd /home/demxdev/w4-lead
R=/home/demxdev/w4-fresh
S=/home/demxdev/w4-secrets
umask 077
if [ ! -f $S/meta.pass ]; then
  mkdir -p $S
  python3 - <<'PY'
import secrets,string,base64
R='/home/demxdev/w4-fresh/secrets/'
g=lambda n:''.join(secrets.choice(string.ascii_letters+string.digits) for _ in range(n))
open(R+'meta.pass','w').write('W4'+g(18))
open(R+'admin-init.pass','w').write('W4a'+g(20))
open(R+'master.key','w').write(base64.b64encode(secrets.token_bytes(32)).decode())
open(R+'enroll.key','w').write('w4enr'+secrets.token_hex(12))
PY
  chmod 600 $S/*
fi
chmod 755 deploy/install/*.sh deploy/server/*.sh deploy/agent/*.sh
SYS=/home/demxdev/w4-secrets/sysdba.pass
if [ ! -f $SYS ]; then echo "$W4_SYS_PW" > $SYS; chmod 600 $SYS; fi
bash -n deploy/install/lib.sh deploy/install/install-platform.sh deploy/install/upgrade-platform.sh deploy/install/uninstall-platform.sh deploy/server/*.sh deploy/agent/*.sh && echo bash_syntax_ok
bash deploy/install/install-platform.sh --install-dir $R --port 18087 --bind 127.0.0.1 --jdbc-url jdbc:dm://127.0.0.1:5237 --meta-user DEMX_W4 --create-schema --sysdba-password-file $SYS --meta-password-file $S/meta.pass --master-key-file $S/master.key --enroll-key-file $S/enroll.key --admin-init-password-file $S/admin-init.pass --admin-user admin --java-home /opt/demx/tools/jdk-17.0.21.1+2 --jar /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar --server-scripts-dir /home/demxdev/w4-lead/deploy/server 2>&1 | tail -25