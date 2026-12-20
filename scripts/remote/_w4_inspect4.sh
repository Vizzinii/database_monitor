f=/home/demxdev/w3-fresh/secrets/meta.pass; pw=$(cat $f)
out=$(printf 'select 1 as X from dual;\n' | timeout 15 /dm/dmdbms/bin/disql "SYSDBA/$pw@127.0.0.1:5237" 2>&1); echo "$out" | head -20
echo '--- meta login with own schema'; pw2=$(cat $f); printf 'select 1 as X from dual;\n' | timeout 15 /dm/dmdbms/bin/disql "DEMX_W3/$pw2@127.0.0.1:5237" 2>&1 | head -12
echo '--- dm server cmd'; ps -ef | grep dm | grep -v grep | cut -c1-200 | head -10