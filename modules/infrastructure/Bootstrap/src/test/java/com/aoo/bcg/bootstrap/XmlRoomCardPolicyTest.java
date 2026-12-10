package com.aoo.bcg.bootstrap;
import com.aoo.bcg.billing.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
final class XmlRoomCardPolicyTest {
 private final String hash="a".repeat(64);
 private JdbcDataSource database()throws Exception{
  var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:xmlprice"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
  try(var c=source.getConnection();var s=c.createStatement()){
   s.execute("CREATE TABLE aoo_room_card_play_registry(game_id BIGINT,play_version VARCHAR,play_code VARCHAR,table_name VARCHAR,release_id BIGINT,index_generation BIGINT,runtime_source_hash VARCHAR,status VARCHAR)");
   s.execute("INSERT INTO aoo_room_card_play_registry VALUES(1001,'chengdu1001-v1.0.0','chengdu1001','aoo_room_card_price_chengdu1001',1003026121001,2026121001,'"+hash+"','ACTIVE')");
  }return source;
 }
 private RoomChargeOperation operation(){return new RoomChargeOperation(123456,"attempt","CREATE",42,42,1001,"chengdu1001-v1.0.0","CN-51-01",RoomChargeOperation.Kind.FIXED,RoomChargeOperation.Context.HALL,RoomChargeOperation.Payer.OWNER,"ROUND_COUNT",8,2,0);}
 private JdbcRoomCostPolicyRepository.XmlPolicy policy(String source){return new JdbcRoomCostPolicyRepository.XmlPolicy(new JdbcRoomCostPolicyRepository.PolicySnapshot(1003026121001L,2026121001L,"b".repeat(64),4,4,"ROOM_CARD",null,"XML_ROOM_CARD_BUSINESS_FAILED_REFUND_V1",0),source);}
 @Test void readsXmlAmountWithoutAnyDatabasePriceTable()throws Exception{
  var source=database();var prices=new JdbcRoomCostPolicyRepository(source,false,op->policy(hash));
  try(var c=source.getConnection()){assertEquals(4,prices.load(c,operation()).amount());}
 }
 @Test void rejectsAnXmlHashThatIsNotBoundToThePublishedRegistry()throws Exception{
  var source=database();var prices=new JdbcRoomCostPolicyRepository(source,false,op->policy("c".repeat(64)));
  try(var c=source.getConnection()){assertThrows(IllegalArgumentException.class,()->prices.load(c,operation()));}
 }
}
