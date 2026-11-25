#!/bin/bash
set -Eeuo pipefail
HERE="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)"
/usr/bin/python3 - "$HERE" <<'PY'
import importlib.util,json,pathlib,sys,tempfile,os,hashlib
r=pathlib.Path(sys.argv[1]);s=importlib.util.spec_from_file_location("r42",r/"runtime-control-r42.py");m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
g=json.loads((r/"graph-manifest-r42.json").read_text());assert g["startOrder"]==m.NODES and g["stopOrder"]==list(reversed(m.NODES)) and len(g["nodes"])==12
seen=set()
for n in g["nodes"]:
 assert all(d in seen for d in n["dependsOn"]);seen.add(n["id"])
 for p in n["readiness"]:
  ok={"status":200,"contentType":"application/json","json":p["jsonEquals"],"sqlResult":"1"};assert m.ready(p,ok) and not m.ready(p,{**ok,"status":503}) and not m.ready(p,{**ok,"timeout":True}) and not m.ready(p,ok,False)
  if p["kind"]!="mysql-sql":
   wrong=dict(p["jsonEquals"]);wrong[next(iter(wrong))]="wrong"
   assert not m.ready(p,{**ok,"contentType":"text/plain"}) and not m.ready(p,{**ok,"json":wrong})
assert sum(len(n["readiness"]) for n in g["nodes"])==13 and len(g["relations"])==10
with tempfile.TemporaryDirectory() as d:
 values={}
 for rel in g["relations"]:
  for field in (rel["callerTokenFileField"],rel["calleeTokenFileField"]):
   p=pathlib.Path(d)/(field.lower());p.write_text("fixture-secret");p.chmod(0o600);values[field]=str(p)
  values[rel["tokenSha256Field"]]=hashlib.sha256(b"fixture-secret").hexdigest()
 m.relations_ok(g,values)
 first=g["relations"][0];values[first["tokenSha256Field"]]="0"*64
 try:m.relations_ok(g,values);raise AssertionError("relation mismatch accepted")
 except m.Reject as e:assert str(e)=="RELATION_SHA_MISMATCH"
print("runner-r42 readiness contract: PASS")
PY
