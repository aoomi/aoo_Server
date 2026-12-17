package com.aoo.bcg.bootstrap;
import com.aoo.bcg.gamespi.*;
import java.lang.reflect.*;
import java.sql.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
final class WaitingDepartureTest {
 static <T> T mock(Class<T> type,InvocationHandler h){return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},h));}
 static boolean check(String[] row,RoomRuntimeIdentity id,RoomRuntimeIdentity ack)throws Exception{
  var rs=mock(ResultSet.class,(p,m,a)->switch(m.getName()){
   case "next" -> true;
   case "getBoolean" -> row[5].equals("1");
   case "getInt" -> Integer.parseInt(row[4]);
   case "getString" -> row[(int)a[0]-1].equals("NULL")? null:row[(int)a[0]-1];
   default -> null;
  });
  var ps=mock(PreparedStatement.class,(p,m,a)->m.getName().equals("executeQuery")?rs:null);
  var c=mock(Connection.class,(p,m,a)->ps);
  var room=new GameRoomHandle(Long.parseLong(row[7]),1,"v",new Object(),id);
  return WaitingDeparture.confirmed(c,new ObjectMapper(),room,Long.parseLong(row[8]),28L,1,ack);
 }
 @org.junit.jupiter.api.Test
 void verifyNonOwnerReceiptAndRejectStaleOrActiveSeats() throws Exception{
  String[] row={"token","LEAVE","""
   {"status":"LEFT","_authorityDeparture":{"instance":"x","epoch":"3","fence":"6","version":"2","seat":"1","request":"token"}}
   ""","LEFT","1","1","""
   {"ownerId":27,"players":{"1":28},"roundNo":0,"stateVersion":2}
   ""","123456","27"};
  var prior=new RoomRuntimeIdentity("x",3,6,2);
  for(int fence:new int[]{6,7}){
   var id=new RoomRuntimeIdentity("x",3,fence,2);
   if(!check(row,id,prior))throw new AssertionError();
   for(String s:List.of("0:key","1:JOIN","2:{\"status\":\"LEFT\"}","3:JOINING","3:JOINED","4:0","5:0","6:{}","8:28")){
    String[] c=row.clone();c[Integer.parseInt(s.substring(0,1))]=s.substring(2);
    if(check(c,id,prior))throw new AssertionError(s);
   }
  }
  for(var id:List.of(new RoomRuntimeIdentity("x",4,6,2),new RoomRuntimeIdentity("y",3,6,2),new RoomRuntimeIdentity("x",3,8,2),new RoomRuntimeIdentity("x",3,6,3)))
   if(check(row,id,prior))throw new AssertionError();
 }
}
