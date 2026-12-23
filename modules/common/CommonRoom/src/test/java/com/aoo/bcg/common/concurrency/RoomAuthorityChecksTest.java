package com.aoo.bcg.common.concurrency;

import static com.aoo.bcg.common.concurrency.RoomAuthorityChecks.*;
import static com.aoo.bcg.common.concurrency.RoomTrusteeClock.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;

/** Standalone isolated candidate probe. No application DB, no mutation of live rooms. */
public final class RoomAuthorityChecksTest {
    private static void check(boolean value) { if(!value)throw new AssertionError(); }
    private static void deny(Runnable bad) {
        try {bad.run();} catch(IllegalStateException | IllegalArgumentException ok){return;}
        throw new AssertionError("accepted invalid evidence");
    }
    private static void run(Release release,int rule,int threshold) throws Exception {
        var room=new Room(release,1,"authority-test",1);
        var owner=new Owner(room,1,101);
        var locked=new HashMap<String,Object>();
        lock(locked,threshold,15);
        var declaration=new Declaration(release,Set.of(rule));
        Probe timerProbe=(version,id,on)->{
            var timer=new SeatTimer(owner,on?locked:Map.of());
            boolean due=timer.begin(1,15,1000).isPresent();
            check(!timer.expire(1,15999));
            for(int n=1;n<=threshold;n++) {
                timer.begin(n,15,1000L+15000L*(n-1));
                check(timer.expire(n,1000L+15000L*n)==on);
                check(!timer.expire(n,1000L+15000L*n));
                check(timer.hosted()==(on && n==threshold));
            }
            return new Observation(version,id,on,due,timer.hosted());
        };
        verify(release,Set.of(rule),declaration,timerProbe);
        deny(()->verify(release,Set.of(rule),null,timerProbe));
        deny(()->verify(release,Set.of(rule,1),declaration,timerProbe));
        deny(()->verify(release,Set.of(rule),declaration,(v,id,on)->new Observation(v,id,on,on,false)));
        deny(()->verify(release,Set.of(rule),declaration,(v,id,on)->new Observation(v,id,on,on,true)));
        var other=new Release(release.gameId(),release.playVersion()+"-other",release.releaseId(),
                release.indexGeneration(),release.sourceHash());
        deny(()->verify(other,Set.of(rule),declaration,timerProbe));
        var mapper=new ObjectMapper();
        var timer=new SeatTimer(owner,locked);
        for(int i=1;i<=threshold;i++) {
            long start=i*15000L;
            long end=timer.begin(i,15,start).orElseThrow();
            var saved=mapper.readValue(mapper.writeValueAsBytes(timer.checkpoint()),Checkpoint.class);
            timer=SeatTimer.restore(owner,locked,saved);
            check(timer.begin(i,15,start+12000).orElseThrow()==end);
            check(timer.expire(i,end));
            check(!SeatTimer.restore(owner,locked,timer.checkpoint()).expire(i,end+1));
        }
        final SeatTimer hosted=SeatTimer.restore(owner,locked,timer.checkpoint());
        var cancel=Map.<String,Object>of("trusteeship",false,"expectedStateVersion",9L);
        check(hosted.hosted() && hosted.begin(threshold+1,15,500000).orElseThrow()==501000);
        deny(()->hosted.cancel(102,cancel,9));
        deny(()->hosted.cancel(101,cancel,10));
        deny(()->SeatTimer.restore(new Owner(room,1,102),locked,hosted.checkpoint()));
        deny(()->SeatTimer.restore(owner,Map.of(),hosted.checkpoint()));
        check(hosted.hosted());
        hosted.cancel(101,cancel,9);
        check(!hosted.hosted() && !hosted.expire(threshold+1,501000));
        deny(()->hosted.cancel(101,cancel,9));
        hosted.begin(threshold+2,15,600000);
        deny(()->hosted.manual(threshold+2,102));
        hosted.manual(threshold+2,101);
        check(!hosted.expire(threshold+2,615000));

        var match=new Match(room,2,"series",2);
        var finalState=new Completion(match,2,true,false);
        var charge=new Settlement(match,"settled",true,false,false,true);
        var archive=new Replay(match,"settled",Set.of(0,1),true);
        requireComplete(match,finalState,charge,archive);
        deny(()->requireComplete(match,new Completion(match,1,true,false),charge,archive));
        deny(()->requireComplete(match,new Completion(match,2,false,false),charge,archive));
        deny(()->requireComplete(match,new Completion(match,2,true,true),charge,archive));
        deny(()->requireComplete(match,finalState,null,archive));
        deny(()->requireComplete(match,finalState,charge,null));
        deny(()->requireComplete(match,finalState,new Settlement(match,"settled",true,false,true,true),archive));
        deny(()->requireComplete(match,finalState,new Settlement(match,"settled",true,true,false,true),archive));
        deny(()->requireComplete(match,finalState,new Settlement(match,"settled",true,false,false,false),archive));
        deny(()->requireComplete(match,finalState,charge,new Replay(match,"settled",Set.of(0),true)));
        deny(()->requireComplete(match,finalState,charge,new Replay(match,"other",Set.of(0,1),true)));
        deny(()->requireComplete(match,finalState,charge,new Replay(match,"settled",Set.of(1,2),true)));
        deny(()->requireComplete(new Match(new Room(release,1,"other",1),2,"series",2),finalState,charge,archive));
    }
    public static void main(String[] args)throws Exception {
        var root=Path.of(args[0]);
        var factory=DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        var doc=factory.newDocumentBuilder().parse(root.resolve("config/xml/chessRule_5000_all_game.xml").toFile());
        var xpath=javax.xml.xpath.XPathFactory.newInstance().newXPath();
        int rule=Integer.parseInt(xpath.evaluate("/objects/commonGroup[@capability='timeoutTrustee']/@rule",doc));
        int threshold=Integer.parseInt(xpath.evaluate("/objects/sample[@key='"+rule+"']/@array",doc));
        var rows=new ObjectMapper().readTree(root.resolve("canonical-identity-runtime-registry.json").toFile()).required("rows");
        Set<Integer> seen=new HashSet<>();
        for(var row:rows) {
            var release=new Release(row.required("gameId").intValue(),row.required("playVersion").textValue(),
                    row.required("releaseId").longValue(),row.required("indexGeneration").longValue(),row.required("sourceHash").textValue());
            check(seen.add(release.gameId()));
            run(release,rule,threshold);
        }
        check(!seen.isEmpty());
        System.out.println("PASS framework timers, release declarations, settlement and replay guards for "+seen.size()
                +" release identities; isolated contracts only, game adapters NOT asserted");
    }
}
