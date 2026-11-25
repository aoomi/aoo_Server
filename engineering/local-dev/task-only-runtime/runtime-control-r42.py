#!/usr/bin/env python3
"""R42 v3.2A static/fake controller; never builds or contacts real resources."""
import argparse,datetime as dt,hashlib,json,os,re,subprocess,sys
from pathlib import Path

SCHEMA="r42-v3.2a"; TASK="R42"; BLOCKED=20
NODES=["db","s3","billing","inventory","referral","version","account","social","gifting","media","gateway","hall"]
PHASES={"PREPARED","PREFLIGHT_BLOCKED","BLOCKED","STOPPED","CLEANED"}
class Reject(Exception): pass
def req(v,c):
 if not v: raise Reject(c)
def canon(v): return json.dumps(v,sort_keys=True,separators=(",",":"),ensure_ascii=False)
def sha(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def now(): return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00","Z")
def regular(p,c):
 p=Path(p); req(p.is_absolute() and p.is_file() and not p.is_symlink(),c); return p.resolve()
def emit(v,rc=0): print(canon(v)); raise SystemExit(rc)
def readj(p,c):
 p=regular(p,c)
 try: v=json.loads(p.read_text())
 except (OSError,json.JSONDecodeError): raise Reject(c)
 req(isinstance(v,dict),c); return v
def atomic(p,v):
 p=Path(p); req(p.parent.is_dir() and not p.parent.is_symlink(),"STATE_PARENT_INVALID")
 t=p.with_name("."+p.name+".new")
 try:
  fd=os.open(t,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
  try: os.write(fd,(canon(v)+"\n").encode()); os.fsync(fd)
  finally: os.close(fd)
  os.replace(t,p); d=os.open(p.parent,os.O_RDONLY)
  try: os.fsync(d)
  finally: os.close(d)
 finally:
  try:t.unlink()
  except FileNotFoundError:pass
def validate_plan(p):
 req(p.get("schemaVersion")==SCHEMA and p.get("task")==TASK,"PLAN_SCHEMA_INVALID")
 s=p.get("source",{}); req(re.fullmatch(r"[0-9a-f]{40}",str(s.get("exactHead",""))),"PLAN_HEAD_INVALID")
 req(isinstance(s.get("snapshotFiles"),list) and isinstance(s.get("allowedDirty"),list),"PLAN_SOURCE_SET_INVALID")
 for x in s["snapshotFiles"]: req(set(x)=={"path","sha256","class"} and re.fullmatch(r"[0-9a-f]{64}",x["sha256"]) and x["class"] in {"java","pom","resources","task"},"PLAN_SNAPSHOT_INVALID")
 for x in s["allowedDirty"]: req(set(x)=={"path","status","sha256"} and re.fullmatch(r"[0-9a-f]{64}",x["sha256"]),"PLAN_DIRTY_INVALID")
 req(set(p)<={"schemaVersion","task","attemptBase","source","resources","payment","adapterMode","blockers","tools","graph"},"PLAN_UNKNOWN_FIELD")
 graph=p.get("graph",{}); req(set(graph)=={"path","sha256"} and re.fullmatch(r"[0-9a-f]{64}",str(graph.get("sha256",""))),"PLAN_GRAPH_INVALID")
 gp=regular(graph["path"],"PLAN_GRAPH_INVALID");req(sha(gp)==graph["sha256"],"GRAPH_SHA_MISMATCH")
 r=p.get("resources",{}); req(set(r)=={"owner","network","containers","volumes","ports","images"},"PLAN_RESOURCES_INVALID");req(re.fullmatch(r"[a-z0-9][a-z0-9-]{2,39}",str(r["owner"])),"OWNER_INVALID")
 req(set(r["containers"])=={"db","s3"} and set(r["volumes"])=={"db","s3"} and set(r["images"])=={"db","s3"},"PLAN_RESOURCE_SET_INVALID")
 names=[r["network"],*r["containers"].values(),*r["volumes"].values()];req(all(re.fullmatch(r"aoo-r42-[a-z0-9-]{1,50}",str(x)) for x in names) and len(names)==len(set(names)),"RESOURCE_NAME_INVALID")
 ports=list(r["ports"].values());req(ports and all(str(x).isdigit() and 1024<=int(x)<=65535 for x in ports) and len(ports)==len(set(map(str,ports))),"RESOURCE_PORT_INVALID")
 req(all(re.fullmatch(r"[a-z0-9./_-]+@sha256:[0-9a-f]{64}",str(x)) for x in r["images"].values()),"IMAGE_DIGEST_INVALID")
 pay=p.get("payment",{}); req(pay.get("mode")=="TASK_LOCAL_UNPROVEN","PAYMENT_MODE_INVALID"); req(re.fullmatch(r"https://127\.0\.0\.1:[0-9]{4,5}/checkout",str(pay.get("checkoutUrl",""))),"PAYMENT_URL_INVALID")
 req(isinstance(p.get("blockers"),list) and p["blockers"],"PLAN_BLOCKERS_EMPTY")
def validate_source(p):
 s=p["source"]; root=Path(s["repoRoot"]).resolve(); git=p.get("tools",{}).get("git","/usr/bin/git")
 head=subprocess.run([git,"rev-parse","HEAD"],cwd=root,text=True,capture_output=True,check=True).stdout.strip(); req(head==s["exactHead"],"SOURCE_HEAD_MISMATCH")
 raw=subprocess.run([git,"status","--porcelain=v1","-z","--untracked-files=all"],cwd=root,capture_output=True,check=True).stdout
 actual=[]
 for b in raw.split(b"\0"):
  if b: t=b.decode(); req(len(t)>=4,"SOURCE_STATUS_INVALID"); actual.append((t[:2],t[3:]))
 expected=sorted((x["status"],x["path"]) for x in s["allowedDirty"]); req(sorted(actual)==expected,"SOURCE_DIRTY_SET_MISMATCH")
 dirty={x["path"]:x["sha256"] for x in s["allowedDirty"]}
 for x in s["snapshotFiles"]+s["allowedDirty"]:
  q=(root/x["path"]).resolve(); req(q.is_relative_to(root),"SOURCE_PATH_ESCAPE"); regular(q,"SOURCE_FILE_INVALID"); req(sha(q)==x["sha256"],"SOURCE_SHA_MISMATCH")
 for x in s["snapshotFiles"]:
  if x["class"] in {"java","pom","resources"}: req(x["path"] not in dirty,"PROTECTED_SOURCE_DIRTY")
def cfg_lines(pp,p,a,root):
 s=p["source"]; r=p["resources"]; v={"R42_SCHEMA_VERSION":SCHEMA,"R42_ATTEMPT_ID":a,"R42_ATTEMPT_ROOT":str(root),"R42_CONFIG_PATH":str(root/"config.env"),"R42_PLAN_PATH":str(pp),"R42_PLAN_SHA256":sha(pp),"R42_GRAPH_PATH":p["graph"]["path"],"R42_GRAPH_SHA256":p["graph"]["sha256"],"R42_OWNER":r["owner"],"R42_SOURCE_REPO_ROOT":s["repoRoot"],"R42_SOURCE_EXACT_HEAD":s["exactHead"],"R42_PAYMENT_PROVIDER_MODE":p["payment"]["mode"],"BILLING_PROVIDER_CHECKOUT_URL":p["payment"]["checkoutUrl"],"R42_ADAPTER_MODE":p.get("adapterMode","BLOCKED"),"R42_NETWORK_NAME":r["network"]}
 for group,prefix in (("containers","R42_CONTAINER_"),("volumes","R42_VOLUME_"),("ports","R42_PORT_"),("images","R42_IMAGE_")):
  for k,x in r[group].items():v[prefix+k.upper()]=str(x)
 return "\n".join(f"{k}={v[k]}" for k in sorted(v))+"\n"
def loadcfg(p):
 p=regular(p,"CONFIG_INVALID"); v={}
 for line in p.read_text().splitlines():
  if not line or line.startswith("#"):continue
  req(re.fullmatch(r"[A-Z][A-Z0-9_]*=[^\n\r`$;]+",line),"CONFIG_LITERAL_INVALID"); k,x=line.split("=",1); req(k not in v,"CONFIG_DUPLICATE"); v[k]=x
 need={"R42_SCHEMA_VERSION","R42_ATTEMPT_ID","R42_ATTEMPT_ROOT","R42_CONFIG_PATH","R42_PLAN_PATH","R42_PLAN_SHA256","R42_GRAPH_PATH","R42_GRAPH_SHA256","R42_OWNER","R42_SOURCE_REPO_ROOT","R42_SOURCE_EXACT_HEAD","R42_PAYMENT_PROVIDER_MODE","BILLING_PROVIDER_CHECKOUT_URL","R42_ADAPTER_MODE","R42_NETWORK_NAME"}; req(need<=v.keys(),"CONFIG_REQUIRED_MISSING")
 req(v["R42_CONFIG_PATH"]==str(p) and v["R42_SCHEMA_VERSION"]==SCHEMA,"CONFIG_IDENTITY_INVALID"); req(re.fullmatch(r"https://127\.0\.0\.1:[0-9]{4,5}/checkout",v["BILLING_PROVIDER_CHECKOUT_URL"]),"PAYMENT_URL_INVALID")
 req(sha(regular(v["R42_GRAPH_PATH"],"GRAPH_INVALID"))==v["R42_GRAPH_SHA256"],"GRAPH_SHA_MISMATCH")
 for k in v:req(not re.search(r"_(TOKEN|PASSWORD|SECRET|KEY)$",k),"SCALAR_SECRET_FORBIDDEN")
 return v
def sp(c):return Path(c["R42_ATTEMPT_ROOT"])/"state-v1.json"
def state(c,phase):return {"schemaVersion":1,"task":TASK,"attemptId":c["R42_ATTEMPT_ID"],"owner":c["R42_OWNER"],"phase":phase,"planSha256":c["R42_PLAN_SHA256"],"graphSha256":c["R42_GRAPH_SHA256"],"configSha256":sha(c["R42_CONFIG_PATH"]),"firstFailure":None,"nodes":{},"docker":{"network":None,"containers":{},"volumes":{}},"preserved":{"volumes":True,"data":True,"logs":True},"updatedAtUtc":now()}
def prepare(pp,a):
 req(re.fullmatch(r"[a-z0-9][a-z0-9-]{0,39}",a),"ATTEMPT_ID_INVALID"); pp=regular(pp,"PLAN_INVALID"); p=readj(pp,"PLAN_INVALID"); validate_plan(p); validate_source(p)
 base=Path(p.get("attemptBase",os.environ.get("R42_ATTEMPT_BASE","/tmp"))).resolve(); root=base/("aoo-c3-runtime-matrix-r42-"+a); req(root.parent==base,"ATTEMPT_ROOT_INVALID")
 req(not root.exists(),"ATTEMPT_MUST_BE_ABSENT");root.mkdir(mode=0o700)
 cp=root/"config.env"; content=cfg_lines(pp,p,a,root)
 fd=os.open(cp,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
 try:os.write(fd,content.encode());os.fsync(fd)
 finally:os.close(fd)
 c=loadcfg(cp); atomic(sp(c),state(c,"PREPARED")); emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":a,"phase":"prepare","status":"PREPARED","configPath":str(cp),"timestamp":now()})
def block(c,bs):
 x=state(c,"PREFLIGHT_BLOCKED");x["firstFailure"]={"stage":"admission","code":bs[0]};atomic(sp(c),x);emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":c["R42_ATTEMPT_ID"],"phase":"preflight","status":"BLOCKED","blockers":bs,"resource_changes":"0","timestamp":now()},BLOCKED)
def ledger(c,op,target):
 req(c["R42_ADAPTER_MODE"]=="FAKE" and os.environ.get("R42_FAKE_LEDGER"),"REAL_RESOURCE_PHASE_NOT_AUTHORIZED");p=regular(os.environ["R42_FAKE_LEDGER"],"FAKE_LEDGER_INVALID")
 with p.open("a") as f:f.write(canon({"operation":op,"target":target})+"\n")
def proc_ok(a,b):
 for k in ("pid","pgid","processStart","jarPath","jarSha256"):req(a.get(k)==b.get(k),"PROCESS_IDENTITY_MISMATCH")
def docker_ok(a,b,c):
 for k in ("id","created","name","imageDigest"):req(a.get(k)==b.get(k),"DOCKER_IDENTITY_MISMATCH")
 l=b.get("labels",{});req(l.get("aoo.task")==TASK and l.get("aoo.attempt")==c["R42_ATTEMPT_ID"] and l.get("aoo.owner")==c["R42_OWNER"]==a.get("owner"),"DOCKER_LABEL_MISMATCH")
def relations_ok(graph,values):
 for r in graph["relations"]:
  keys=(r["callerTokenFileField"],r["calleeTokenFileField"],r["tokenSha256Field"])
  req(all(k in values for k in keys),"RELATION_FIELD_MISSING")
  a=regular(values[keys[0]],"RELATION_FILE_INVALID");b=regular(values[keys[1]],"RELATION_FILE_INVALID")
  req((a.stat().st_mode&0o077)==0 and (b.stat().st_mode&0o077)==0,"RELATION_FILE_MODE_INVALID")
  req(sha(a)==sha(b)==values[keys[2]],"RELATION_SHA_MISMATCH")
def lifecycle(c,a):
 if a in {"start","purge-data"}:emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":c["R42_ATTEMPT_ID"],"phase":a,"status":"BLOCKED","blockers":["R42_PHASE_NOT_AUTHORIZED" if a=="start" else "PURGE_DATA_REQUIRES_SEPARATE_AUTHORIZATION"],"resource_changes":"0","timestamp":now()},BLOCKED)
 x=readj(sp(c),"STATE_INVALID");req(x.get("phase") in PHASES and x.get("attemptId")==c["R42_ATTEMPT_ID"] and x.get("owner")==c["R42_OWNER"] and x.get("graphSha256")==c["R42_GRAPH_SHA256"],"STATE_INVALID")
 if a=="status":emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":c["R42_ATTEMPT_ID"],"phase":"status","status":x["phase"],"resource_changes":"0","timestamp":now()})
 if x["phase"]=="CLEANED" or (a=="stop" and x["phase"]=="STOPPED"):emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":c["R42_ATTEMPT_ID"],"phase":a,"status":x["phase"],"resource_changes":"0","timestamp":now()})
 req(c["R42_ADAPTER_MODE"]=="FAKE" and os.environ.get("R42_FAKE_OBSERVED_STATE"),"REAL_RESOURCE_PHASE_NOT_AUTHORIZED");o=readj(os.environ["R42_FAKE_OBSERVED_STATE"],"FAKE_OBSERVED_INVALID");n=0
 for i in reversed(NODES):
  if i in x["nodes"]:proc_ok(x["nodes"][i],o.get("nodes",{}).get(i,{}));ledger(c,"TERM",str(x["nodes"][i]["pid"]));n+=1
 for k,v in x["docker"]["containers"].items():docker_ok(v,o.get("docker",{}).get("containers",{}).get(k,{}),c);ledger(c,"stop" if a=="stop" else "rm-container",v["id"]);n+=1
 if a=="cleanup" and x["docker"]["network"]:
  v=x["docker"]["network"];z=o.get("docker",{}).get("network",{});req(all(v.get(k)==z.get(k) for k in ("id","created","name")) and z.get("labels",{}).get("aoo.attempt")==c["R42_ATTEMPT_ID"],"DOCKER_IDENTITY_MISMATCH");ledger(c,"rm-network",v["id"]);n+=1
 x["phase"]="STOPPED" if a=="stop" else "CLEANED"
 if a=="stop":x["nodes"]={}
 if a=="cleanup":x["docker"]["containers"]={};x["docker"]["network"]=None
 x["preserved"]={"volumes":True,"data":True,"logs":True};x["updatedAtUtc"]=now();atomic(sp(c),x);emit({"schemaVersion":SCHEMA,"task":TASK,"attempt":c["R42_ATTEMPT_ID"],"phase":a,"status":x["phase"],"resource_changes":str(n),"preserved":x["preserved"],"timestamp":now()})
def ready(p,r,process=True):
 if not process or r.get("timeout") or r.get("status")!=p.get("expectedStatus"):return False
 if p.get("kind")=="mysql-sql":return r.get("sqlResult")=="1"
 return str(r.get("contentType","")).startswith("application/json") and isinstance(r.get("json"),dict) and all(r["json"].get(k)==v for k,v in p.get("jsonEquals",{}).items())
def main():
 q=argparse.ArgumentParser();q.add_argument("action");q.add_argument("path");q.add_argument("attempt",nargs="?");a=q.parse_args()
 if a.action=="prepare":req(a.attempt,"ARGUMENT_INVALID");prepare(Path(a.path),a.attempt)
 req(a.attempt is None,"ARGUMENT_INVALID");c=loadcfg(Path(a.path))
 if a.action=="preflight":p=readj(c["R42_PLAN_PATH"],"PLAN_INVALID");req(sha(c["R42_PLAN_PATH"])==c["R42_PLAN_SHA256"],"PLAN_SHA_MISMATCH");req(sha(c["R42_GRAPH_PATH"])==c["R42_GRAPH_SHA256"],"GRAPH_SHA_MISMATCH");validate_plan(p);validate_source(p);block(c,list(p["blockers"])+["REAL_RESOURCE_PHASE_NOT_AUTHORIZED"])
 req(a.action in {"status","start","stop","cleanup","purge-data"},"ACTION_INVALID");lifecycle(c,a.action)
if __name__=="__main__":
 try:main()
 except Reject as e:print(canon({"schemaVersion":SCHEMA,"task":TASK,"status":"BLOCKED","code":str(e)}),file=sys.stderr);raise SystemExit(BLOCKED)
 except (OSError,ValueError,subprocess.SubprocessError):print(canon({"schemaVersion":SCHEMA,"task":TASK,"status":"BLOCKED","code":"SAFE_INTERNAL_ERROR"}),file=sys.stderr);raise SystemExit(BLOCKED)
