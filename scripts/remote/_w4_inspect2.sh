echo '--- sudo'; sudo -n true 2>&1 && echo SUDO_OK || echo SUDO_NO
echo '--- systemctl'; systemctl --version 2>&1 | head -1; systemctl list-units --type=service --no-pager 2>&1 | head -5
echo '--- sysdba secrets files'; ls -la /home/demxdev/.dem-lab 2>/dev/null; find /home/demxdev -maxdepth 2 -name '*dem-lab*' -o -maxdepth 2 -name '*sysdba*' -o -maxdepth 2 -name '*exam*' 2>/dev/null | head -20
echo '--- exam env'; env | grep -i -E 'SYSDBA|EXAM|DEMX' | sed 's/=.*/=<redacted>/'
echo '--- w3 secrets names'; ls -la /home/demxdev/w3-fresh/secrets | awk '{print $1, $5, $9}'
echo '--- deploy dirs'; ls /home/demxdev/southgrid-dem/deploy
echo '--- dexp help'; /dm/dmdbms/bin/dexp help 2>&1 | head -25