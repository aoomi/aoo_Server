#!/usr/bin/env python3
"""Isolated tests. Creates and discards its own P-256 key; never touches installed trust."""
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode=True
SERVER=Path(__file__).resolve().parents[3]
tool=SERVER/'engineering/local-dev/tool-inputs/room-opening-publication-v2.py'
spec=importlib.util.spec_from_file_location('staged_opening_tool',tool)
candidate=importlib.util.module_from_spec(spec)
spec.loader.exec_module(candidate)

class Checks(unittest.TestCase):
    def setUp(self):
        self.scratch=tempfile.TemporaryDirectory(prefix='aoo-room-opening-v2-')
        self.addCleanup(self.scratch.cleanup)
        self.root=Path(self.scratch.name)
        self.xml=self.root/'config/xml';self.xml.mkdir(parents=True)
        self.artifacts=self.root/'artifacts';self.artifacts.mkdir()
        self.head=self.xml/'chessGame_1_allgame.xml'
        base='release-input/runtime-metadata-chengdu-xml-joint-20261210.json'
        mirror='modules/infrastructure/Bootstrap/src/local-mirror/resources/runtime-metadata-local-mirror-manifest.json'
        self.base=self.copy(base)
        self.mirror=self.copy(mirror)
        self.evidence=self.root/'compiler-receipt.json'
        self.head.write_text('<objects><sample sid="10008" key="80001" isActive="1" gameId="1004" gameCode="mianning1004" playVersion="mianning1004-v1.0.0" classificationRegionCode="CN-51-34-33" ruleTable="1004" ruleDefinitionTable="5100" commonRuleTable="5000" roomCardTable="6004"/></objects>')
        for name in ('chessRule_5000_all_game.xml','chessRule_5100_mahjong.xml','chessAreaRule_1004_mianning_mahjong.xml'):
            (self.xml/name).write_text('<objects/>')
        (self.xml/'chessRoomCardCost_6004_mianning_mahjong.xml').write_text('<objects><sample key="0208" roomCardNum="4"/><sample key="0212" roomCardNum="5"/><sample key="0216" roomCardNum="6"/></objects>')
        self.identity={'gameId':1004,'gameCode':'mianning1004','playVersion':'mianning1004-v1.0.0','classificationRegionCode':'CN-51-34-33'}
        self.facts={**self.identity,'clientRuntimeEntry':'mahjong-catalog-common','dispatch':'mahjong.mianning1004.dispatch',
            'statePush':'common.room.state_push','roomFlow':'LOCAL_TEST_ONLY','normalizedSourceHash':'a'*64,
            'roomCardQuoteByRound':{'8':4,'12':5,'16':6},'playablePairs':[[2,8],[2,12],[2,16]]}
        for key in ('providerArtifact','clientRuntimeArtifact'):
            content=('test bytes, not an entitlement or actual compiled artifact: '+key).encode()
            name=key+'.bin';(self.artifacts/name).write_bytes(content)
            self.facts[key]={'basename':name,'sha256':candidate.sha(content)}
        self.write_evidence()
    def copy(self,name):
        p=self.root/name;p.parent.mkdir(parents=True,exist_ok=True);shutil.copy(SERVER/name,p);return p
    def write_evidence(self):
        self.facts['inputFileDigests']={p.name:candidate.sha(p.read_bytes()) for p in self.xml.glob('*.xml') if p!=self.head}
        self.evidence.write_bytes(candidate.canonical({'kind':candidate.COMPILER,'inputOneSha256':candidate.sha(self.head.read_bytes()),'rows':[self.facts]}))
    def draft(self,has_facts=True):
        return candidate.prepare(self.xml,self.base,self.mirror,self.evidence if has_facts else None,self.artifacts)
    def issuer(self):
        d=self.root/'config/room-opening-v2-trust';d.mkdir()
        self.tmp_key=self.root/'fixture-key.pem';self.public=d/'issuer-public.pem'
        subprocess.run(['/usr/bin/openssl','ecparam','-name','prime256v1','-genkey','-noout','-out',str(self.tmp_key)],check=True,capture_output=True)
        os.chmod(self.tmp_key,0o600)
        subprocess.run(['/usr/bin/openssl','ec','-in',str(self.tmp_key),'-pubout','-out',str(self.public)],check=True,capture_output=True)
        (d/'policy.json').write_bytes(candidate.canonical({'purpose':candidate.POLICY,'scope':'LOCAL_TEST_ACCOUNTS_ONLY',
            'issuer':'SELF_TEST_ONLY','algorithm':'ES256-DER','publicKeySha256':candidate.sha(self.public.read_bytes())}))
    def signed(self,draft=None,alter=None):
        draft=self.draft() if draft is None else draft
        req=self.root/'request.json';raw=candidate.canonical(draft);req.write_bytes(raw)
        approved=self.root/'receipt.json'; signature=self.root/'receipt.sig'
        clock=int(time.time())
        value={'kind':candidate.ISSUED,'scope':'LOCAL_TEST_ACCOUNTS_ONLY','issuer':'SELF_TEST_ONLY',
               'requestSha256':candidate.sha(raw),'baseCanonicalSha256':candidate.BASE32_SHA,
               'issuedAt':clock-1,'expiresAt':clock+200,'generation':2,
               'rows':[dict(row,releaseId=99123456001,indexGeneration=99123456002) for row in draft['requested']]}
        if alter:alter(value)
        approved.write_bytes(candidate.canonical(value))
        subprocess.run(['/usr/bin/openssl','dgst','-sha256','-sign',str(self.tmp_key),'-out',str(signature),str(approved)],check=True,capture_output=True)
        return req,approved,signature
    def test_single_table_and_facts_no_second_roster(self):
        self.assertEqual([x['gameId'] for x in self.draft()['requested']],[1004])
        self.assertEqual(self.draft(False)['rejected'][0]['reason'],'COMPILED_PROVIDER_EVIDENCE_NOT_AVAILABLE')
        self.head.write_text(self.head.read_text().replace('isActive="1"','isActive="0"'))
        self.write_evidence();self.assertEqual(self.draft()['requested'],[])
    def test_missing_legal_price_and_untrusted_provider_bytes_refuse(self):
        price=self.xml/'chessRoomCardCost_6004_mianning_mahjong.xml'
        price.write_text(price.read_text().replace('key="0216"','key="0416"'))
        self.write_evidence()
        with self.assertRaisesRegex(candidate.Refused,'ROOM_CARD_PRICE'):
            self.draft()
        price.write_text(price.read_text().replace('key="0416"','key="0216"'));self.write_evidence()
        (self.artifacts/'providerArtifact.bin').write_text('changed fixture')
        with self.assertRaisesRegex(candidate.Refused,'ARTIFACT_BYTES_CHANGED'):
            self.draft()
    def test_immutable_existing_catalog_and_manual_meta_denied(self):
        self.head.write_text(self.head.read_text().replace('gameId="1004"','gameId="1004" releaseId="1"'))
        self.write_evidence()
        with self.assertRaisesRegex(candidate.Refused,'MANUAL_ISSUANCE'):
            self.draft()
        self.base.write_bytes(self.base.read_bytes()+b'\n')
        with self.assertRaisesRegex(candidate.Refused,'ORIGINAL_TRUST'):
            self.draft()
    def test_protected_local_issuer_and_canonical_proof(self):
        self.issuer();paths=self.signed()
        grant=candidate.verify_issued(self.root,*paths)
        self.assertEqual(grant['generation'],2)
        body=json.loads(paths[1].read_bytes());body['generation']=99;paths[1].write_bytes(candidate.canonical(body))
        with self.assertRaisesRegex(candidate.Refused,'SIGNATURE_REJECTED'):
            candidate.verify_issued(self.root,*paths)
        paths=self.signed(alter=lambda p:p.update(expiresAt=p['issuedAt']+1))
        with self.assertRaisesRegex(candidate.Refused,'LEASE_NOT_CURRENT'):
            candidate.verify_issued(self.root,*paths)
    def test_no_issuer_wrong_original_release_id_cannot_activate(self):
        unresolved=[self.root/'request.json']*3
        with self.assertRaisesRegex(candidate.Refused,'NO_APPROVED_LOCAL'):
            candidate.verify_issued(self.root,*unresolved)
        self.issuer()
        release=json.loads(self.base.read_bytes())['rows'][0]['releaseId']
        paths=self.signed(alter=lambda p:p['rows'][0].update(releaseId=release))
        with self.assertRaisesRegex(candidate.Refused,'COLLIDES_WITH_ORIGINAL32'):
            candidate.verify_issued(self.root,*paths)
    def test_ready_and_compare_swap_conflict_only_produces_stage_decision(self):
        self.issuer();grant=candidate.verify_issued(self.root,*self.signed())
        previous={'generation':1}
        Health={'scope':'LOCAL_TEST_ACCOUNTS_ONLY','status':'READY','generation':2,'baseCanonicalSha256':candidate.BASE32_SHA,
               'verifiedManifestSha256':candidate.sha(candidate.canonical(grant))}
        result=candidate.compare_and_stage(previous,previous,grant,Health)
        self.assertEqual(result['status'],'STAGING_CANDIDATE_READY_NOT_ACTIVE')
        self.assertTrue(result['retainExistingRoomLocks'])
        with self.assertRaisesRegex(candidate.Refused,'CAS_MISMATCH'):
            candidate.compare_and_stage(previous,{'generation':2},grant,Health)
        with self.assertRaisesRegex(candidate.Refused,'PROOF_MISMATCH'):
            candidate.compare_and_stage(previous,previous,grant,dict(Health,status='FAILED'))
        self.assertFalse((self.root/'active.json').exists())

if __name__=='__main__':
    unittest.main(verbosity=2)
