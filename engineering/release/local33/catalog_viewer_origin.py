"""Mac only. Expand round viewer-origin tables with frozen DDL and explicit Mac approval."""
import ctypes,subprocess,tempfile,zlib
from pathlib import Path
import catalog_prices as prices,catalog_fence as cf
from successor import need,sha,canonical
from rehearse import ROOT
NAMES=['aoo_club_viewer_origin']
SQL='6e969552e9900ddf6ecc9599ed155ebfbcf0b21d9ff650896800c179f3dd0b72'
JAVA='8e18734113d2a226b5f5c3b908d9b8afc0c4624200315572598b2c7413855e32'
AUTH='4c23f9142c9ff0a04256ac10bb233025064f7e4ddc097396d06f1520134e04ab'
REQUEST=PARENT='338ad2b39fcecfc3d3a76171a66b07cd349d0356abb32392259047ef99ec118a'

def ddl():
    p=cf.pre.pinned(Path(__file__).with_name('V20261221_47__viewer_origin.sql'),SQL)
    parts=[x.strip()+';\n' for x in p.read_text().split(';') if x.strip()]
    need(len(parts)==1 and all(x.startswith('CREATE TABLE '+t+' (') for x,t in zip(parts,NAMES)),'viewer-origin schema mismatch')
    return dict(zip(NAMES,parts))

def entry(table,n):
    cf.pre.pinned(cf.HERE/'viewer-origin-authorization.txt',AUTH)
    need(n==182 and table in NAMES,'wrong viewer-origin table')
    sql=ddl()[table]
    return dict(rank=n,version='20261221.'+str(n-135),script=f'V20261221_{n-135}__viewer_origin.sql',
        checksum=ctypes.c_int32(zlib.crc32(''.join(sql.splitlines()).encode())).value,sql=sql,change=3000000000+n,
        source=SQL,table=table,plan=REQUEST,approval=AUTH,owner=int(AUTH[:15],16))

def check(q,t):
    need(t==NAMES[0],'wrong origin table')
    actual=q(f"SELECT column_name,column_type,is_nullable,column_key FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='{t}' ORDER BY ordinal_position")
    need([line.strip().split() for line in actual.splitlines()]==[
        ['room_id','bigint','unsigned','NO','PRI'],['account_id','bigint','unsigned','NO'],
        ['club_id','bigint','unsigned','NO'],['created_at','datetime(3)','NO']],'origin columns mismatch')
    checks=q(f"SELECT a.check_clause FROM information_schema.check_constraints a JOIN information_schema.table_constraints b USING(constraint_schema,constraint_name) WHERE b.table_schema=DATABASE() AND b.table_name='{t}' AND b.constraint_type='CHECK' AND b.enforced='YES'")
    need(checks=='((`room_id` > 0) and (`account_id` > 0) and (`club_id` > 0))','invalid origin constraint')
    need(q(f"SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='{t}'")=='1','wrong origin keys')

def compile_at(run):
    import catalog_carry
    cp=catalog_carry.compile_at(run)
    subprocess.run([cf.formal.JAVA/'javac','-proc:none','-cp',cp,'-d',run,
                    cf.pre.pinned(cf.HERE/'CatalogViewerOrigin.java',JAVA)],check=True,env=cf.formal.ENV)
    return cp

def migrate(pin,dry):
    import joint_scope,edge_host as h,retire_mac
    need(pin==PARENT,'wrong Mac predecessor')
    with cf.pre.shared_locks(),joint_scope.bind():
        rec=h.read(h.mac.POINTER)
        current,ops,ctrl,route=h.live(rec)
        need(current['planSha256']==PARENT,'changed active environment')
        import release_registry
        reg=release_registry.verify(pin)
        need(reg['filesSha256']==current['filesSha256'],'unverified active registry')
        q=cf.local()
        need(q("SELECT COUNT(*) FROM aoo_hall_idempotency WHERE operation='VIEWER_SCOPE'")=='0','prior viewer records exist')
        rank=int(retire_mac.approved_schema(q))
        need(rank in (181,182),'catalog migration missing')
        history=prices.history(q,rank)
        done=[x for x in history if x['table'] in NAMES]
        need([x['table'] for x in done]==NAMES[:len(done)] and all(x['plan']==REQUEST for x in done),'viewer-origin lineage mismatch')
        for t in NAMES[len(done):]:
            need(q(f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='{t}'")=='0','unknown viewer-origin table')
        if len(done)==1:return dict(status='VERIFIED',rank=rank)
        run=Path(tempfile.mkdtemp(dir=cf.OUT,prefix='viewer-origin-'))
        cp=compile_at(run)
        for row in history:(run/'migrations'/row['script']).write_text(row['sql'])
        edge=rec['edge']; guard=ops['guard']; row=edge['slots'][edge['slot']]['gateway']
        for t in NAMES[len(done):]:
            r=entry(t,rank+1)
            (run/'migrations'/r['script']).write_text(r['sql'])
            for mode in (['inspect'] if dry else ['inspect','install']):
                h.mac.safe_clock()
                now=h.request(ctrl,expected=edge)
                need(rec==h.read(h.mac.POINTER) and now['generation']==route['generation'] and
                     not now['parked'] and now['files']==route['files'] and now['node']==route['node'],'changed service')
                cfg=guard['snapshot'](row['pid'])
                need(guard['state_digest'](cfg)==row['parameters'],'runtime drift')
                guard['check_db_binding'](cfg,'GATEWAY')
                env={k:cfg['env'][k] for k in ('GATEWAY_DATABASE_URL','GATEWAY_DATABASE_USER','GATEWAY_DATABASE_PASSWORD')}
                if mode=='install':prices.rt.install_once(prices.HOME/(str(rank+1)+'.json'),canonical(r))
                result=subprocess.run([cf.formal.JAVA/'java','-Xmx192m','-cp',cp,'com.aoo.bcg.local33.CatalogViewerOrigin',
                    str(rank+1),str(r['owner']),t,mode],cwd=run,env=dict(cf.formal.ENV,**env),capture_output=True,timeout=100)
                if result.returncode:
                    line=next((l for l in result.stderr.decode(errors='replace').splitlines() if 'at com.aoo.bcg.local33.Catalog' in l),'unknown')
                    raise RuntimeError('viewer-origin migration '+mode+' failed at '+line.strip()[:120])
                need(result.stdout.strip().endswith(('VIEWER_ORIGIN_'+mode).encode()),'missing migration proof')
            if dry:return dict(status='CHECKED',nextTable=t,rank=rank,remaining=1-len(done))
            rank+=1
            need(retire_mac.approved_schema(q)==str(rank),'unexpected migration receipt')
        return dict(status='VERIFIED',rank=rank,generation=edge['generation'],evidence=str(run))
