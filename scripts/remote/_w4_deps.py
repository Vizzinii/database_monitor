import zipfile, io, re, os
def gav_from_zf(zf):
    out = set()
    for n in zf.namelist():
        if n.startswith('META-INF/maven/') and n.endswith('/pom.properties'):
            text = zf.read(n).decode('utf-8','ignore')
            g = re.search(r'^groupId=(.+)$', text, re.M); a = re.search(r'^artifactId=(.+)$', text, re.M); v = re.search(r'^version=(.+)$', text, re.M)
            if g and a and v: out.add('%s:%s:%s' % (g.group(1).strip(), a.group(1).strip(), v.group(1).strip()))
    return out
allg = set()
server = '/home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar'
with zipfile.ZipFile(server) as z:
    for n in z.namelist():
        if n.startswith('BOOT-INF/lib/') and n.endswith('.jar'):
            try:
                with zipfile.ZipFile(io.BytesIO(z.read(n))) as zz: allg |= gav_from_zf(zz)
            except Exception as e: print('skip', n, e)
    allg |= gav_from_zf(z)
with zipfile.ZipFile('/home/demxdev/w4-lead/artifacts/demx-agent.jar') as z:
    allg |= gav_from_zf(z)
allg = sorted(allg)
print('gavs', len(allg))
open('/home/demxdev/w4-lead/evidence/W4/deps-gav.txt','w').write('\n'.join(allg)+'\n')
for g in allg: print(g)