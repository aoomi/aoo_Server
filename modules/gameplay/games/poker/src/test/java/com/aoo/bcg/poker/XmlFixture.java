package com.aoo.bcg.poker;
import com.aoo.bcg.gamespi.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;

final class XmlFixture {
 static final ObjectMapper JSON=new ObjectMapper();
 static PdkGameProvider provider(String code){
  return new PdkGameProvider(new GameDescriptor(Integer.parseInt(code.substring(code.length()-4)),code,code,GameCategory.POKER,PaoDeKuaiFamily.CODE,RegionScope.CITY,"sichuan",code,code+"-v1.0.0"));
 }
 static PdkGameProvider generic(){
  return new PdkGameProvider(new GameDescriptor(9001,"fixture","fixture",GameCategory.POKER,PaoDeKuaiFamily.CODE,RegionScope.CITY,"sichuan","fixture","1.0.0"));
 }
 @SuppressWarnings("unchecked") static RoomCreationContext load(String file,long room,long owner){
  try(var input=XmlFixture.class.getResourceAsStream("/pdk/"+file+".json")){
   var rules=JSON.readValue(Objects.requireNonNull(input,file),Map.class);
   var book=(Map<String,Object>)rules.get(PdkFrozenOpening.KEY);
   var h="a".repeat(64);
   var source=new RoomSnapshotMetadataSource(Long.valueOf((String)book.get("releaseId")),h,h,"c","e","p","s",Long.valueOf((String)book.get("indexGeneration")),(String)book.get("regionCode"),(String)book.get("sourceHash"));
   return new RoomCreationContext(room,owner,rules,null,source);
  }catch(Exception failure){throw new AssertionError(failure);}
 }
 static PaoDeKuaiConfig config(String file){
  var ctx=load(file,700311,100);
  return PdkPublishedRuleOptions.apply(PdkFrozenOpening.compile(ctx,file.split("-")[0]),PdkStandardRules.defaults());
 }
}
