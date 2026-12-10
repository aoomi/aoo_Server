package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.ChengduMahjongBaseScore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.Element;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Current XML groups are the source of UI choices and the pinned runtime projection. */
final class ChessGroupConfiguration {
    static final String FORMAT="chess-groups-v1";
    static XmlGameConfigurationRepository.Game load(Path root,Element game,Map<Integer,Element> groups,Map<Integer,Element> definitions,ObjectMapper json)throws Exception{
        long id=Long.parseLong(required(game,"gameId"));
        if(id!=1001&&id!=2001)throw invalid("group runtime is restricted to Chengdu games");
        int table=Integer.parseInt(required(game,"ruleDefinitionTable")),common=Integer.parseInt(required(game,"commonRuleTable"));
        Map<String,Object> book=new TreeMap<>();
        for(var e:definitions.entrySet())if(e.getKey()/10000==table||e.getKey()/10000==common){
            var row=e.getValue();book.put(e.getKey().toString(),Map.of("ruleId",e.getKey(),"type",Integer.parseInt(required(row,"runtimeType")),"xmlType",Integer.parseInt(required(row,"type")),"array",numbers(required(row,"array")),"memo",row.getAttribute("memo")));
        }
        List<Map<String,Object>> fields=new ArrayList<>(),rows=new ArrayList<>();
        for(var e:groups.entrySet()){
            Element g=e.getValue();var ids=numbers(required(g,"rule"));int index=Integer.parseInt(required(g,"defaultIndex"));
            boolean multi=required(g,"isCheckBox").equals("0"),visible=required(g,"show").equals("1");
            if(index < -1||index>=ids.size()||!multi&&index<0)throw invalid("invalid defaultIndex for group "+e.getKey());
            String key="xmlGroup_"+e.getKey();String text=required(g,"text");String[] labels=text.split("\\|",-1);
            List<Map<String,Object>> options=new ArrayList<>();
            for(int i=0;i<ids.size();i++){
                var rule=map(book.get(ids.get(i).toString()));if(rule.isEmpty())throw invalid("missing group rule "+ids.get(i));
                String label=labels.length==ids.size()?labels[i].trim():String.valueOf(rule.get("memo"));
                options.add(Map.of("value",i,"label",label,"ruleId",ids.get(i),"parameters",rule.get("array"),"runtimeType",rule.get("type")));
            }
            int firstType=((Number)options.getFirst().get("runtimeType")).intValue();
            String title=switch(firstType){case 8->"局数";case 10->"人数与牌组";case 28->"底分";case 50->"房卡支付";case 51->"离线解散";case 52->"操作时间";case 54->"准备方式";case 64->"小结算";case 65->"进入方式";case 2->"自摸";case 7->"封顶";default->multi?"可选玩法":"玩法规则";};
            Map<String,Object> field=new LinkedHashMap<>();field.put("key",key);field.put("label",title);field.put("helpText",text);
            field.put("control",multi?"checkbox":"radio");field.put("visible",visible);field.put("disabled",!visible);field.put("order",fields.size());
            field.put("xmlGroupId",e.getKey());field.put("defaultIndex",index);field.put("isCheckBox",multi?0:1);field.put("options",options);
            field.put("defaultValue",multi?(index<0?List.of():List.of(index)):index);fields.add(field);
            rows.add(Map.of("key",key,"ruleIds",ids,"visible",visible,"multi",multi));
        }
        Path cost;
        try(var files=Files.list(root)){cost=files.filter(p->p.getFileName().toString().matches("chessRoomCardCost_"+required(game,"roomCardTable")+"(?:_[^/]+)?\\.xml")).reduce((a,b)->{throw invalid("duplicate room card table");}).orElseThrow(()->invalid("missing room card table"));}
        var factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD,"");factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        Map<String,Object> costs=new TreeMap<>();
        try(var in=Files.newInputStream(cost)){var list=factory.newDocumentBuilder().parse(in).getElementsByTagName("sample");for(int i=0;i<list.getLength();i++){
            var row=(Element)list.item(i);String key=Integer.toString(Integer.parseInt(required(row,"key")));int amount=Integer.parseInt(required(row,"roomCardNum"));
            if(amount<0||costs.putIfAbsent(key,amount)!=null)throw invalid("invalid room card cost key "+key);
        }}
        Map<String,Object> identity=new TreeMap<>();var attrs=game.getAttributes();for(int i=0;i<attrs.getLength();i++){var a=attrs.item(i);if(!Set.of("releaseId","indexGeneration","bundleHash","endpoint").contains(a.getNodeName()))identity.put(a.getNodeName(),a.getNodeValue());}
        Map<String,Object> data=Map.of("definitions",book,"groups",rows,"fields",fields,"roomCardCosts",costs,"identity",identity);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(freeze(data))));
        Map<String,Object> catalog=new LinkedHashMap<>();catalog.put("gameId",id);
        for(String key:List.of("gameCode","displayName","categoryCode","familyCode","playVersion","classificationRegionCode","classificationName","regionType","regionScope","sourceModule"))catalog.put(key,required(game,key));
        catalog.put("releaseId",Long.parseLong(required(game,"releaseId")));catalog.put("indexGeneration",Long.parseLong(required(game,"indexGeneration")));catalog.put("configurationSource","NEWSERVER_XML");
        Map<String,Object> schema=new LinkedHashMap<>();schema.putAll(catalog);schema.put("sourceHash",hash);schema.put("fields",fields);schema.put("roomMeasureKind","ROUND_COUNT");
        Map<String,Object> ui=new LinkedHashMap<>();ui.put("fields",fields.stream().filter(f->Boolean.TRUE.equals(f.get("visible"))).toList());ui.put("configurationSource","NEWSERVER_XML");ui.put("roomRuleSourceHash",hash);ui.put("roomCardCosts",costs);ui.put("roomCardKeyFormula","players*100+rounds");ui.put("xmlGroupFormat",FORMAT);
        if(id==ChengduMahjongBaseScore.GAME_ID
                && greatestOptionParameter(fields,8)<=ChengduMahjongBaseScore.MAX_ROUNDS
                && greatestOptionParameter(fields,10)<=ChengduMahjongBaseScore.MAX_PLAYERS){
            // Advertise the separate room input without changing signed XML option content.
            int defaultBase=fields.stream().filter(f->((Number)f.get("defaultIndex")).intValue()>=0)
                    .map(f->map(((List<?>)f.get("options")).get(((Number)f.get("defaultIndex")).intValue())))
                    .filter(option->Objects.equals(option.get("runtimeType"),28))
                    .mapToInt(option->((Number)((List<?>)option.get("parameters")).getFirst()).intValue())
                    .findFirst().orElseThrow(()->invalid("missing Chengdu base-score default"));
            ui.put(ChengduMahjongBaseScore.UI_KEY,ChengduMahjongBaseScore.input(defaultBase));
        }
        for(String key:List.of("bundle","scene","smallSettleTemplate","bigSettleTemplate"))ui.put(key,required(game,key));
        Map<String,Object> config=new LinkedHashMap<>(catalog);config.put("xmlGroupData",data);config.put("referenceMode",ChengduReferenceConfiguration.SOURCE);config.put("rules",schema);config.put("ui",ui);config.put("sourceHash",hash);config.put("cacheEpoch",catalog.get("indexGeneration"));config.put("components",json.readValue(required(game,"componentsJson"),Object.class));config.put("bundleHash",required(game,"bundleHash"));
        for(String key:List.of("snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))config.put(key,required(game,key));
        return new XmlGameConfigurationRepository.Game(freeze(catalog),freeze(config),Map.of(),required(game,"endpoint"),required(game,"compatibilityFloor"),hash);
    }
    @SuppressWarnings("unchecked") static Map<String,Object> normalize(XmlGameConfigurationRepository.Game game,Map<String,Object> submitted){
        if(submitted.containsKey("baseScore"))throw HallError.bad("HALL_RULE_UNKNOWN_FIELD","baseScore is an authoritative runtime value");
        Map<String,Object> xmlChoices=new LinkedHashMap<>(submitted);
        Integer customBase=null;
        if(game.id()==ChengduMahjongBaseScore.GAME_ID
                &&map(game.configuration().get("ui")).containsKey(ChengduMahjongBaseScore.UI_KEY)
                &&xmlChoices.containsKey(ChengduMahjongBaseScore.REQUEST_KEY)){
            try {customBase=ChengduMahjongBaseScore.minorUnits(xmlChoices.remove(ChengduMahjongBaseScore.REQUEST_KEY));}
            catch(IllegalArgumentException invalid){throw HallError.bad("HALL_RULE_VALUE_INVALID",invalid.getMessage());}
        }
        var selected=LobbyRoomRuleSchemaValidator.validate(game.configuration().get("rules"),xmlChoices,game.id(),game.playVersion());
        var data=map(game.configuration().get("xmlGroupData"));var book=map(data.get("definitions"));Map<String,Object> types=new TreeMap<>();List<Integer> ids=new ArrayList<>();List<String> summary=new ArrayList<>();
        for(var group:(List<Map<String,Object>>)data.get("groups")){
            var candidates=(List<Integer>)group.get("ruleIds");Object raw=selected.get(String.valueOf(group.get("key")));
            for(Object index:raw instanceof Collection<?> c?c:List.of(raw)){
                int n=((Number)index).intValue(),id=candidates.get(n);var row=map(book.get(Integer.toString(id)));String type=String.valueOf(row.get("type"));
                Object previous=types.putIfAbsent(type,row);if(previous!=null&&!previous.equals(row))throw HallError.bad("HALL_RULE_VALUE_INVALID","同一规则类型不能同时选择不同选项："+row.get("memo"));
                ids.add(id);if(Boolean.TRUE.equals(group.get("visible")))
                    summary.add(customBase!=null&&"28".equals(type)?"底分："+ChengduMahjongBaseScore.display(customBase):String.valueOf(row.get("memo")));
            }
        }
        int players=parameter(types,"10",0),rounds=parameter(types,"8",0),base=parameter(types,"28",0);
        String key=Integer.toString(Math.addExact(Math.multiplyExact(players,100),rounds));Object cost=map(data.get("roomCardCosts")).get(key);
        if(cost==null)throw HallError.bad("HALL_ROOM_CARD_PRICE_MISSING","房卡表未配置人数和局数组合："+key);
        Map<String,Object> result=new LinkedHashMap<>();result.put("chengduReferenceRules",Map.of("source",ChengduReferenceConfiguration.SOURCE,"gameId",game.id(),"ruleIds",ids,"valuesByType",types,"definitions",book));result.put("referenceRuleSummary",summary);result.put("scoreScale",100);result.put("baseScore",customBase!=null?customBase:Math.multiplyExact(base,100));
        result.put(game.id()==2001?"playerCount":"playerNum",players);result.put(game.id()==2001?"roundCount":"setCount",rounds);
        result.put("autoReady",parameter(types,"54",0)==1);result.put("offlineDissolveSeconds",parameter(types,"51",0));result.put("hostingMissThreshold",types.containsKey("71")?parameter(types,"71",0):-1);
        result.put("textChatEnabled",!types.containsKey("63"));result.put("interactionEnabled",!types.containsKey("75"));result.put("gpsAdmissionRequired",types.containsKey("61"));result.put("uniqueIpRequired",types.containsKey("62"));result.put("gpsMinimumDistanceMeters",300);
        result.put("payerMode","OWNER");result.put("xmlRoomCardKey",Integer.parseInt(key));result.put("xmlRoomCardCost",cost);return freeze(result);
    }
    private static int greatestOptionParameter(List<Map<String,Object>> fields,int runtimeType){
        return fields.stream().flatMap(f->((List<?>)f.get("options")).stream()).map(ChessGroupConfiguration::map)
                .filter(option->Objects.equals(option.get("runtimeType"),runtimeType))
                .mapToInt(option->((Number)((List<?>)option.get("parameters")).getFirst()).intValue())
                .max().orElseThrow(()->invalid("missing runtime type "+runtimeType));
    }
    private static int parameter(Map<String,Object> types,String type,int index){var array=(List<?>)map(types.get(type)).get("array");if(array==null||index>=array.size())throw invalid("missing runtime type "+type);return ((Number)array.get(index)).intValue();}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object x){return x instanceof Map<?,?> m?(Map<String,Object>)m:Map.of();}
    private static List<Integer> numbers(String s){return Arrays.stream(s.split("\\|")).map(Integer::parseInt).toList();}
    private static String required(Element e,String k){String s=e.getAttribute(k).trim();if(s.isEmpty())throw invalid("missing "+k);return s;}
    @SuppressWarnings("unchecked") private static <T>T freeze(T value){if(value instanceof Map<?,?> m){Map<String,Object> copy=new TreeMap<>();m.forEach((k,v)->copy.put(String.valueOf(k),freeze(v)));return (T)Collections.unmodifiableMap(copy);}if(value instanceof List<?> l)return (T)l.stream().map(ChessGroupConfiguration::freeze).toList();return value;}
    private static HallError invalid(String s){return new HallError(503,"HALL_XML_CONFIGURATION_INVALID",s);}
}
