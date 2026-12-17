from verify import *
from copy import deepcopy
actor='synthetic@localhost';physical=str(uuid.uuid4())
rows=[['DATASTORE_WITNESS','aoo_login_local_xml_20261210',physical,'3306',actor]]
fees=[]
for g,p in sorted(reference().items()):
 r=[sha(str(i).encode()) for i in range(57)]
 r[:6]=[str(p[k]) for k in ('gameId','regionCode','playVersion','releaseId','indexGeneration','epoch')]
 r[6]=p['sourceHash'];r[8]=p['ruleContentHash'];r[11]=r[24]=p['verifiedPairedBundleHash']
 r[13]=r[21]=r[36]='100.00';r[15]=r[32]='1';r[12]=r[20]=r[22]='ACTIVE'
 triple=[str(p[k]) for k in ('priorRelease','priorGeneration','priorHash')]
 r[25:31]=[p['gameCode'],'ACTIVE',*triple,'aoo_room_card_price_'+p['gameCode']]
 r[31]=r[27];r[33]=r[29];r[43]=CD_RELEASE_RULE if g=='2001' else p['billingRuleHash']
 rows.append([digest(r),*r])
 if g=='2001':
  fees.append(['PRICING_BINDING', '2001', 'chengdu2001', 'aoo_room_card_price_chengdu2001', 'ACTIVE', '2003026121001', '2026121002', 'ca7a7771e9fe70ea1c07de0c394fbffca0e593e1bef5d2e3344d1ac276149738', '2003026120801', '2026120802', 'aac12b834dee02f6f3b041decbd3df76d0f23fa820db291c317753b590711e40', 'HALL', 'NULL', 'NULL', 'NULL', '0', '85414a78f48e2b028ee259dd222a957956eb633d35e823c2685a8a95034213a5', '0', 'ROOM_CARD', '1', 'OWNER', 'PLAY_DEFAULT', 'FIXED'])
  continue
 for a,b,c in itertools.product(['HALL','CLUB','UNION'],['2','3','4'],['8','12','16']):
  fees.append(['PRICING_BINDING',g,r[25],r[30],'ACTIVE',*triple,*triple,a,b,'ROUND_COUNT',c,'1',sha((g+a+b+c).encode()),str(p['configuredPrices'][b.zfill(2)+c.zfill(2)]),'ROOM_CARD','1',{'HALL':'OWNER','CLUB':'CLUB','UNION':'UNION'}[a],'EXACT','FIXED'])
rows+=fees
def call(t):return verify(''.join('\t'.join(r)+'\n' for r in t),sha(physical.encode()),sha(actor.encode()))
assert call(rows)['status']=='HOLD_INDEPENDENT_REVIEW'
cases=[rows[:-1],rows+[rows[-1]],rows[:-1]+[rows[-2]]]
for i,j,value in [(0,1,'other'),(0,2,str(uuid.uuid4())),(0,4,'root@localhost'),(1,9,'d86c3973'+'0'*56),(2,9,'2b66'+'0'*60),(1,0,'a'*64),(1,44,'f'*64),(2,32,'0'),(3,12,'5'),(4,14,'32'),(5,15,'0'),(7,11,'other'),(12,8,'1'),(13,10,'0'*64),(14,16,''),(10,17,'0'),(12,18,'OTHER'),(16,19,'0'),(24,20,'OWNER'),(23,21,'ANY'),(30,22,'FREE')]:
 t=deepcopy(rows);t[i][j]=value;cases.append(t)
for t in cases:
 try:call(t)
 except ValueError:continue
 raise AssertionError('negative control accepted')
print('synthetic HOLD,',len(cases),'negative controls rejected; no database access')
