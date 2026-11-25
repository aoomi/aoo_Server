#!/bin/bash
set -Eeuo pipefail
HERE="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)"; T="$(mktemp -d "${TMPDIR:?}.r42.XXXXXX")"; trap 'rm -rf "$T"' EXIT
R="$T/repo";mkdir "$R";git -C "$R" init -q;echo protected >"$R/pom.xml";git -C "$R" add .;git -C "$R" -c user.name=t -c user.email=t@invalid commit -qm init
H="$(git -C "$R" rev-parse HEAD)";S="$(shasum -a 256 "$R/pom.xml"|awk '{print $1}')";P="$T/plan.json";mkdir "$T/base"
python3 - "$P" "$R" "$H" "$S" "$T/base" <<'PY'
import json,sys
p,r,h,s,b=sys.argv[1:];g=str(__import__('pathlib').Path(__file__).resolve())
graph="/Users/aoo/Code/Game/aoo/Server/engineering/local-dev/task-only-runtime/graph-manifest-r42.json";gs=__import__('hashlib').sha256(open(graph,'rb').read()).hexdigest()
json.dump({"schemaVersion":"r42-v3.2a","task":"R42","attemptBase":b,"source":{"repoRoot":r,"exactHead":h,"snapshotFiles":[{"path":"pom.xml","sha256":s,"class":"pom"}],"allowedDirty":[]},"graph":{"path":graph,"sha256":gs},"resources":{"owner":"r42-v32a-test","network":"aoo-r42-test-net","containers":{"db":"aoo-r42-test-db","s3":"aoo-r42-test-s3"},"volumes":{"db":"aoo-r42-test-db-data","s3":"aoo-r42-test-s3-data"},"ports":{"payment":"19443","db":"23306","s3":"19000"},"images":{"db":"mysql@sha256:"+"1"*64,"s3":"minio@sha256:"+"2"*64}},"payment":{"mode":"TASK_LOCAL_UNPROVEN","checkoutUrl":"https://127.0.0.1:19443/checkout"},"adapterMode":"FAKE","blockers":["S3_IMAGE_DIGEST_UNRESOLVED"]},open(p,"w"))
PY
O="$(/bin/bash "$HERE/runner-r42.sh" prepare "$P" test)";C="$(python3 -c 'import json,sys;print(json.load(sys.stdin)["configPath"])'<<<"$O")"
set +e;B="$(/bin/bash "$HERE/runner-r42.sh" preflight "$C" 2>"$T/e")";X=$?;set -e;[[ $X == 20 && ! -s "$T/e" ]];python3 -c 'import json,sys;x=json.load(sys.stdin);assert x["status"]=="BLOCKED" and x["resource_changes"]=="0"'<<<"$B"
/bin/bash "$HERE/runner-r42.sh" status "$C">/dev/null;set +e;/bin/bash "$HERE/runner-r42.sh" start "$C">/dev/null;A=$?;/bin/bash "$HERE/runner-r42.sh" purge-data "$C">/dev/null;D=$?;set -e;[[ $A == 20 && $D == 20 ]]
:>"$T/ledger";python3 - "$C" "$T/seen" <<'PY'
import json,sys,pathlib
c=pathlib.Path(sys.argv[1]);root=c.parent;state=json.load(open(root/'state-v1.json'));owner=state['owner'];attempt=state['attemptId']
nodes={};
for n,pid in [('gateway',4101),('hall',4102)]:nodes[n]={'pid':pid,'pgid':pid,'processStart':'100','jarPath':'/fixture/'+n+'.jar','jarSha256':str(pid)*16}
containers={};
for n,ch in [('db','a'),('s3','b')]:containers[n]={'id':ch*64,'created':'2026-11-24T00:00:00Z','name':'aoo-r42-test-'+n,'imageDigest':'sha256:'+ch*64,'owner':owner}
network={'id':'c'*64,'created':'2026-11-24T00:00:00Z','name':'aoo-r42-test-net','labels':{'aoo.task':'R42','aoo.attempt':attempt,'aoo.owner':owner}}
state['nodes']=nodes;state['docker']={'containers':containers,'network':network,'volumes':{'db':{'name':'preserved-db'},'s3':{'name':'preserved-s3'}}};json.dump(state,open(root/'state-v1.json','w'))
observed={'nodes':nodes,'docker':{'containers':{},'network':network}}
for n,v in containers.items():observed['docker']['containers'][n]={**v,'labels':{'aoo.task':'R42','aoo.attempt':attempt,'aoo.owner':owner}}
json.dump(observed,open(sys.argv[2],'w'))
PY
R42_FAKE_LEDGER="$T/ledger" R42_FAKE_OBSERVED_STATE="$T/seen" /bin/bash "$HERE/runner-r42.sh" stop "$C">/dev/null;grep -q '"operation":"TERM","target":"4102"' "$T/ledger";grep -q '"operation":"stop"' "$T/ledger"
before="$(wc -l<"$T/ledger")";R42_FAKE_LEDGER="$T/ledger" R42_FAKE_OBSERVED_STATE="$T/seen" /bin/bash "$HERE/runner-r42.sh" stop "$C">/dev/null;[[ "$(wc -l<"$T/ledger")" == "$before" ]]
R42_FAKE_LEDGER="$T/ledger" R42_FAKE_OBSERVED_STATE="$T/seen" /bin/bash "$HERE/runner-r42.sh" cleanup "$C">/dev/null;grep -q '"operation":"rm-container"' "$T/ledger";grep -q '"operation":"rm-network"' "$T/ledger";! grep -q 'volume' "$T/ledger"
python3 - "$HERE" "$T/ledger" <<'PY'
import importlib.util,json,pathlib,sys
s=importlib.util.spec_from_file_location('r42',pathlib.Path(sys.argv[1])/'runtime-control-r42.py');m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
ops=[json.loads(x)['operation'] for x in open(sys.argv[2])];assert ops==['TERM','TERM','stop','stop','rm-container','rm-container','rm-network']
p={'pid':1,'pgid':1,'processStart':'a','jarPath':'/x','jarSha256':'0'*64}
try:m.proc_ok(p,{**p,'processStart':'b'});raise AssertionError('process drift accepted')
except m.Reject as e:assert str(e)=='PROCESS_IDENTITY_MISMATCH'
c={'R42_ATTEMPT_ID':'test','R42_OWNER':'owner'};d={'id':'a'*64,'created':'t','name':'n','imageDigest':'sha256:'+'b'*64,'owner':'owner'};o={**d,'labels':{'aoo.task':'R42','aoo.attempt':'wrong','aoo.owner':'owner'}}
try:m.docker_ok(d,o,c);raise AssertionError('docker drift accepted')
except m.Reject as e:assert str(e)=='DOCKER_LABEL_MISMATCH'
PY
echo dirty>>"$R/pom.xml";set +e;/bin/bash "$HERE/runner-r42.sh" prepare "$P" dirty>/dev/null 2>"$T/d";Q=$?;set -e;[[ $Q == 20 ]];grep -q SOURCE_DIRTY_SET_MISMATCH "$T/d";echo 'runner-r42 lifecycle contract: PASS'
