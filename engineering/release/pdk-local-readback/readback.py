#!/usr/bin/env python3
"""Mac-only exact PDK configuration and price export. Never loads credentials from another process."""
import os,subprocess,sys,tempfile,shutil
from pathlib import Path
from verify import ROOT,verify,reference,require,sha,json

SERVER=ROOT.parents[2]
JDK=Path.home()/'Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home/bin'
LIB=Path.home()/'.m2/repository'
DRUID=LIB/'com/alibaba/druid/1.2.28/druid-1.2.28.jar'
MYSQL=LIB/'com/mysql/mysql-connector-j/26.7.0/mysql-connector-j-26.7.0.jar'
SOURCE=SERVER/'modules/common/CommonRoom/src/main/java/com/aoo/bcg/common/persistence/DriverManagerDataSource.java'
BASIC={'HOME':str(Path.home()),'PATH':'/usr/bin:/bin','LANG':'en_US.UTF-8'}
def build(work,test=False):
 cp=os.pathsep.join(map(str,[work,DRUID,MYSQL]))
 args=[JDK/'javac','-proc:none','-cp',cp,'-d',work,SOURCE,'PdkReadback.java']
 if test:args.append('ReadbackTest.java')
 subprocess.run(args,cwd=ROOT,env=BASIC,check=True)
 return [JDK/'java','-cp',cp]
def export():
 require(sys.platform=='darwin' and len(sys.argv)==1,'only Mac local, no arguments')
 keys=['AOO_LOCAL_MYSQL_'+x for x in ['HOST','PORT','DATABASE','USER','PASSWORD']]
 require(all(os.getenv(k) for k in keys),'no authorized local Game reader in this command environment')
 keys.extend(k for k in ('PDK_READBACK_UUID_SHA256','PDK_READBACK_ACTOR_SHA256') if k in os.environ)
 env={**BASIC,**{k:os.environ[k] for k in keys}}
 for game,p in reference().items():
  xml=next((SERVER/'config/xml').glob('chessRoomCardCost_'+('7000' if game=='2001' else '7001')+'_*.xml'))
  require(sha(xml.read_bytes())==p['xmlSha'],'XML price table drift')
 parent=SERVER/'work/pdk-readback'
 parent.mkdir(mode=0o700,parents=True,exist_ok=True)
 require(not parent.is_symlink() and parent.stat().st_uid==os.getuid() and not parent.stat().st_mode&0o077,'unsafe output directory')
 with tempfile.TemporaryDirectory(dir=parent) as tmp:
  work=Path(tmp);raw=work/'snapshot.tsv'
  command=build(work)+['PdkReadback',raw]
  result=subprocess.run(command,cwd=ROOT,env=env,capture_output=True,timeout=75)
  require(result.returncode==0,'local DB witness, scope or read failed')
  data=raw.read_text()
  witness=data.splitlines()[0].split('\t')
  pins={k:sha(witness[i].encode()) for k,i in [('PDK_READBACK_UUID_SHA256',2),('PDK_READBACK_ACTOR_SHA256',4)]}
  report=verify(data,env.get('PDK_READBACK_UUID_SHA256'),env.get('PDK_READBACK_ACTOR_SHA256'))
  report.update(observedWitness=pins,independentlyPinned=all(k in env for k in pins))
  destination=Path(tempfile.mkdtemp(dir=parent,prefix='verified-'))
  raw.rename(destination/'snapshot.tsv')
  (destination/'comparison.json').write_text(json.dumps(report,indent=2))
  print('HOLD_INDEPENDENT_REVIEW',destination)
if __name__=='__main__':
 os.umask(0o077)
 try:export()
 except (ValueError,OSError,StopIteration,subprocess.SubprocessError) as e:
  print('HOLD',str(e) if type(e)==ValueError else 'readback unavailable',file=sys.stderr)
  sys.exit(2)
