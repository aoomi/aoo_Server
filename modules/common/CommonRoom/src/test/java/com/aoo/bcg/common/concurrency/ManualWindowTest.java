package com.aoo.bcg.common.concurrency;
import java.util.Map;
import com.aoo.bcg.common.concurrency.RoomTrusteeClock.*;
import com.aoo.bcg.common.concurrency.RoomAuthorityChecks.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class ManualWindowTest {
 final Release v=new Release(1,"v",12,55,"0".repeat(64));
 final Owner me=new Owner(new Room(v,555555,"a",7),0,11);
 final Owner other=new Owner(new Room(v,555555,"a",8),0,11);
 @Test void legacyOff(){
  var t=new SeatTimer(me,Map.of());assertTrue(t.begin(1,15,0).isEmpty());
  assertThrows(IllegalStateException.class,()->SeatTimer.restore(me,Map.of(),new Checkpoint(me,1,5,0,0,false)));
 }
 @Test void manualOnly()throws Exception{
  var t=new SeatTimer(me,Map.of());assertEquals(16000,t.beginWindow(me,1,15,1000).orElseThrow());
  assertTrue(t.begin(1,15,5000).isEmpty());
  assertThrows(IllegalStateException.class,()->t.extendOnce(other,1,11,3,3,2500,30));
  assertThrows(IllegalStateException.class,()->t.extendOnce(me,1,22,3,3,2500,30));
  assertThrows(IllegalStateException.class,()->t.extendOnce(me,1,11,2,3,2500,30));
  assertEquals(46000,t.extendOnce(me,1,11,3,3,2500,30));
  var m=new com.fasterxml.jackson.databind.ObjectMapper();
  var s=SeatTimer.restore(me,Map.of(),m.readValue(m.writeValueAsBytes(t.checkpoint()),Checkpoint.class));
  assertThrows(IllegalStateException.class,()->s.extendOnce(me,1,11,4,4,2600,30));
  assertEquals(46000,s.beginWindow(me,1,15,3000).orElseThrow());
  assertFalse(s.expire(me,1,47000));assertFalse(s.hosted());assertEquals(0,s.checkpoint().count());
  assertThrows(IllegalStateException.class,()->s.manual(other,1,11));
  s.manual(me,1,11);assertTrue(s.checkpoint().resolved());
 }
 @Test void automatic(){
  var t=new SeatTimer(me,Map.of(RoomTrusteeClock.LOCK,1));t.beginWindow(me,1,10,0);
  assertThrows(IllegalStateException.class,()->t.extendOnce(me,1,11,3,3,10000,30));
  assertEquals(40000,t.extendOnce(me,1,11,3,3,9999,30));
  assertFalse(t.expire(me,1,10000));assertTrue(t.expire(me,1,40000));
  assertFalse(t.expire(me,1,40001));assertTrue(t.hosted());
 }
}
