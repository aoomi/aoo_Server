"""Offline consistency check only. No network or SQL execution."""
import hashlib,json,re,sys,uuid,itertools
from pathlib import Path
ROOT=Path(__file__).resolve().parent
sha=lambda b:hashlib.sha256(b).hexdigest()
SQL='e60ad9c3c9b7bc4c517781a5bd185f418ad2c942e9d222921922af08eedb1186'
REF='50c6cbf7c7ba9d440bd37b1e500ec462d439b783c9ca379a02848d25084840d2'
def require(ok,msg):
 if not ok:raise ValueError(msg)
def reference():
 raw=(ROOT/'historical-reference.json').read_bytes()
 require(sha(raw)==REF and sha((ROOT/'select-only-pdk-current-config-billing.sql').read_bytes())==SQL,'material drift')
 return json.loads(raw)
def hexadecimal(s):return re.fullmatch('[0-9a-f]{64}',s)!=None
def digest(r):
 values=[]
 for i,x in enumerate(r):
  if i in (0,3,4,5,15,27,28,31,32):
   require(x.isdigit(),'numeric schema');values.append(str(int(x)))
  elif i in (13,21,36):
   require(re.fullmatch('[0-9]+[.][0-9]{2}',x),'decimal schema');values.append(x)
  else:values.append(json.dumps(x,ensure_ascii=False))
 return sha(('['+', '.join(values)+']').encode())
CD_RELEASE_RULE='37dd050041ea70ade723648e858a790349b696d939659fa6bc53327e7fdf6643'
CD_UNBOUND_SHA='3388383f6802966f4da32274ea0195c53729e8b166b1ea53bbe1505fee573580'
def verify(data,expected_physical,expected_actor):
 lines=[x.split('\t') for x in data.splitlines()]
 require(len(lines)==31,'expected witness, 2 configuration rows, 1 unbound legacy record and 27 exact cells')
 witness=lines[0]
 require(len(witness)==5 and witness[:2]==['DATASTORE_WITNESS','aoo_login_local_xml_20261210'] and witness[3]=='3306','datastore')
 require(re.fullmatch('[0-9a-f-]{36}',witness[2]) and uuid.UUID(witness[2]).int and (expected_physical is None or sha(witness[2].encode())==expected_physical),'physical witness')
 require((expected_actor is None or sha(witness[4].encode())==expected_actor) and witness[4].split('@')[0].lower() not in ('root','aoo_admin_service','') and 'flyway' not in witness[4].lower(),'actor witness')
 return dict(verify_rows(lines[1:]),sourceDigest=sha(data.encode()))
def verify_rows(rows):
 refs=reference()
 require(len(rows)==30,'configuration and pricing row count')
 require(sha(('\t'.join(rows[2])+'\n').encode())==CD_UNBOUND_SHA,'Chengdu unbound record drift')
 cells={};commitments={};prices={};versions={}
 for (g,p),line in zip(sorted(refs.items()),rows[:2],strict=True):
  require(len(line)==58 and all(x not in ('','NULL','\\N') for x in line),'configuration schema')
  r=line[1:]
  require(r[:6]==[str(p[k]) for k in ('gameId','regionCode','playVersion','releaseId','indexGeneration','epoch')],'active pointer')
  require(r[6]==p['sourceHash'] and r[8]==p['ruleContentHash'],'Mac compiled source or rule')
  require(r[11]==r[24]==p['verifiedPairedBundleHash'],'compiled bundle')
  require(r[25:31]==[p['gameCode'],'ACTIVE',str(p['priorRelease']),str(p['priorGeneration']),p['priorHash'],'aoo_room_card_price_'+p['gameCode']],'registry')
  require(r[31]==r[27] and r[33]==r[29] and r[43]==(CD_RELEASE_RULE if g=='2001' else p['billingRuleHash']),'pricing release or rule')
  require(all(hexadecimal(r[i]) for i in [*range(6,12),23,24,29,33,34,*range(42,57)]),'snapshot hash')
  require(digest(r)==line[0],'aggregate MySQL JSON digest')
  commitments[g]=line[0]
 for row in rows[3:]:
  require(len(row)==23 and row[0]=='PRICING_BINDING' and row[1]=='2003','pricing schema')
  g=row[1];p=refs[g];triple=[str(p[k]) for k in ('priorRelease','priorGeneration','priorHash')]
  require(row[2:11]==[p['gameCode'],'aoo_room_card_price_'+p['gameCode'],'ACTIVE']+triple*2,'pricing pointer')
  key=(g,row[11],row[12],row[14])
  require(row[13]=='ROUND_COUNT' and row[15]=='1' and hexadecimal(row[16]) and key not in cells,'cell binding')
  require(row[17].isdigit() and row[18]=='ROOM_CARD' and row[19].isdigit() and int(row[19])>0,'price or policy version')
  require(row[20]=={'HALL':'OWNER','CLUB':'CLUB','UNION':'UNION'}.get(row[11]) and row[21:]==['EXACT','FIXED'],'payer or billing kind')
  require(row[12] in ('2','3','4') and row[14] in ('8','12','16'),'player or round scope')
  xml_key=row[12].zfill(2)+row[14].zfill(2)
  require(int(row[17])==p['configuredPrices'][xml_key],'amount differs from XML')
  prices['/'.join(key)]=int(row[17])
  versions['/'.join(key)]=int(row[19])
  cells[key]=row[16]
 require(set(cells)==set(itertools.product(["2003"],('HALL','CLUB','UNION'),('2','3','4'),('8','12','16'))),'pricing coverage')
 require(len(set(cells.values()))==27,'duplicate price commitment')
 return dict(status='HOLD_INDEPENDENT_REVIEW',chengduUnboundRecord=CD_UNBOUND_SHA,chengduXml7000=refs['2001']['configuredPrices'],chengduPhysicalRule=CD_RELEASE_RULE,chengduManifestRule=refs['2001']['billingRuleHash'],joinedDigests=commitments,priceCommitments={'/'.join(k):v for k,v in sorted(cells.items())},liangshanAmountsVerified=True,amountMinor=prices,policyVersion=versions,signingAuthorized=False)
if __name__=='__main__':
 try:
  if len(sys.argv)!=4:raise ValueError('usage: verify.py raw.tsv expected_uuid_sha256 expected_actor_sha256')
  result=verify(Path(sys.argv[1]).read_bytes().decode(),sys.argv[2],sys.argv[3]);print(json.dumps(result,sort_keys=True))
 except (OSError,ValueError,TypeError,KeyError) as error:
  print('HOLD',str(error) if type(error)==ValueError else 'invalid input',file=sys.stderr);sys.exit(2)
