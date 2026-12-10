package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.Element;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Data-only compiler for the two reference games. Gameplay interpretation stays in their providers. */
final class ChengduReferenceConfiguration {
    static final String FORMAT="chengdu-reference-v2";
    static final String SOURCE="NEWSERVER_CHENGDU_V1";
    private ChengduReferenceConfiguration(){}

    static XmlGameConfigurationRepository.Game load(Element game,Map<Integer,Element> groups,
            Map<Integer,Element> definitions,ObjectMapper json)throws Exception{
        int id=Integer.parseInt(required(game,"gameId"));
        if(id!=1001&&id!=2001)throw invalid("reference format is restricted to the two Chengdu games");
        int table=game.hasAttribute("ruleDefinitionTable")?Integer.parseInt(required(game,"ruleDefinitionTable")):(id==2001?50:52);
        Map<String,Object> book=new TreeMap<>();
        for(var row:definitions.entrySet())if(row.getKey()/10000==table){
            Element rule=row.getValue();book.put(String.valueOf(row.getKey()),Map.of("ruleId",row.getKey(),"type",Integer.parseInt(required(rule,"type")),
                    "array",numbers(required(rule,"array")),"memo",rule.getAttribute("memo")));
        }
        List<Map<String,Object>> groupRows=new ArrayList<>();
        for(Element group:groups.values())groupRows.add(Map.of("id",Integer.parseInt(required(group,"key")),"ruleIds",numbers(required(group,"rule")),
                "multi","1".equals(required(group,"isCheckBox")),"defaultIndex",Integer.parseInt(required(group,"defaultIndex"))));
        List<Map<String,Object>> fields=new ArrayList<>();Map<String,Object> bindings=new LinkedHashMap<>();Set<String> keys=new HashSet<>();
        for(Element field:children(game,"referenceField")){
            String key=required(field,"key"),control=required(field,"control");if(!keys.add(key))throw invalid("duplicate reference field "+key);
            Map<String,Object> publicField=new LinkedHashMap<>();publicField.put("key",key);publicField.put("label",required(field,"label"));
            publicField.put("control",control);publicField.put("order",fields.size());publicField.put("referenceGameId",id);
            List<Map<String,Object>> options=new ArrayList<>();List<Object> defaults=new ArrayList<>();Map<String,Object> optionBindings=new LinkedHashMap<>();
            for(Element option:children(field,"option")){
                Object value=json.readValue(required(option,"valueJson"),Object.class);
                if(!(value instanceof String||value instanceof Number||value instanceof Boolean))throw invalid("reference option must be a scalar");
                List<Integer> ids=option.getAttribute("ruleIds").isBlank()?List.of():numbers(option.getAttribute("ruleIds"));
                for(int ruleId:ids)if(!book.containsKey(String.valueOf(ruleId)))throw invalid("reference option outside game rule table");
                String identity=json.writeValueAsString(value);if(optionBindings.putIfAbsent(identity,ids)!=null)throw invalid("duplicate reference option");
                options.add(Map.of("value",value,"label",required(option,"label")));
                if("true".equals(option.getAttribute("default")))defaults.add(value);
            }
            if(control.equals("number")){
                if(!options.isEmpty())throw invalid("numeric reference field must not have options");
                publicField.put("defaultValue",json.readValue(required(field,"defaultJson"),Object.class));
                for(String bound:List.of("min","max","step"))publicField.put(bound,new BigDecimal(required(field,bound)));
            }else{
                if(!Set.of("radio","checkbox").contains(control)||options.isEmpty()||control.equals("radio")&&defaults.size()!=1)throw invalid("invalid reference field defaults");
                publicField.put("options",options);publicField.put("defaultValue",control.equals("checkbox")?defaults:defaults.getFirst());
            }
            if("false".equals(field.getAttribute("visible")))publicField.put("visible",false);
            fields.add(publicField);bindings.put(key,optionBindings);
        }
        if(fields.isEmpty())throw invalid("reference configuration must expose fields");
        List<Map<String,Object>> compositions=new ArrayList<>();
        for(Element composition:children(game,"referenceComposition")){
            Object when=json.readValue(required(composition,"whenJson"),Object.class);
            if(!(when instanceof Map<?,?>))throw invalid("composition condition must be an object");
            List<Integer> ids=numbers(required(composition,"ruleIds"));for(int ruleId:ids)if(!book.containsKey(String.valueOf(ruleId)))throw invalid("unknown composition rule");
            compositions.add(Map.of("when",when,"ruleIds",ids));
        }
        if(compositions.isEmpty())throw invalid("missing reference compositions");
        List<Integer> fixed=game.getAttribute("fixedReferenceRuleIds").isBlank()?List.of():numbers(game.getAttribute("fixedReferenceRuleIds"));
        for(int ruleId:fixed)if(!book.containsKey(String.valueOf(ruleId)))throw invalid("unknown fixed client rule");
        Map<String,Object> content=new LinkedHashMap<>();
        content.put("fields",fields);content.put("bindings",bindings);content.put("groups",groupRows);content.put("definitions",book);content.put("compositions",compositions);content.put("fixedRuleIds",fixed);
        Map<String,String> identityAttributes=new TreeMap<>();var attributes=game.getAttributes();
        for(int i=0;i<attributes.getLength();i++){var a=attributes.item(i);if(!Set.of("releaseId","indexGeneration","bundleHash","endpoint").contains(a.getNodeName()))identityAttributes.put(a.getNodeName(),a.getNodeValue());}
        content.put("identity",identityAttributes);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(freeze(content))));
        Map<String,Object> catalog=new LinkedHashMap<>();catalog.put("gameId",id);
        for(String key:List.of("gameCode","displayName","categoryCode","familyCode","playVersion","classificationRegionCode","classificationName","regionType","regionScope","sourceModule"))catalog.put(key,required(game,key));
        long release=Long.parseLong(required(game,"releaseId")),generation=Long.parseLong(required(game,"indexGeneration"));
        if(release<=0||generation<=0)throw invalid("positive reference release and generation required");
        catalog.put("releaseId",release);catalog.put("indexGeneration",generation);catalog.put("configurationSource","NEWSERVER_XML");
        Map<String,Object> schema=new LinkedHashMap<>();schema.put("gameId",id);schema.put("gameCode",catalog.get("gameCode"));schema.put("playVersion",catalog.get("playVersion"));schema.put("sourceHash",hash);schema.put("fields",fields);schema.put("roomMeasureKind","ROUND_COUNT");
        Map<String,Object> ui=new LinkedHashMap<>();ui.put("fields",fields);ui.put("configurationSource","NEWSERVER_XML");ui.put("roomRuleSourceHash",hash);
        for(String key:List.of("bundle","scene","smallSettleTemplate","bigSettleTemplate"))ui.put(key,required(game,key));
        Map<String,Object> config=new LinkedHashMap<>(catalog);config.put("referenceMode",SOURCE);config.put("referenceData",content);config.put("rules",schema);config.put("ui",ui);config.put("sourceHash",hash);config.put("cacheEpoch",generation);
        config.put("components",json.readValue(required(game,"componentsJson"),Object.class));config.put("bundleHash",required(game,"bundleHash"));
        for(String key:List.of("snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))config.put(key,required(game,key));
        return new XmlGameConfigurationRepository.Game(freeze(catalog),freeze(config),Map.of(),required(game,"endpoint"),required(game,"compatibilityFloor"),hash);
    }

    @SuppressWarnings("unchecked") static Map<String,Object> normalize(XmlGameConfigurationRepository.Game game,Map<String,Object> submitted,ObjectMapper json){
        if(submitted.containsKey("baseScore"))throw HallError.bad("HALL_RULE_UNKNOWN_FIELD","reference rooms submit baseScoreDisplay");
        Map<String,Object> validated=LobbyRoomRuleSchemaValidator.validate(game.configuration().get("rules"),submitted,game.id(),game.playVersion());
        Map<String,Object> data=(Map<String,Object>)game.configuration().get("referenceData");Map<String,Object> book=(Map<String,Object>)data.get("definitions");
        List<Map<String,Object>> fields=(List<Map<String,Object>>)data.get("fields");Map<String,Object> bindings=(Map<String,Object>)data.get("bindings");
        Map<String,Object> selections=new LinkedHashMap<>(validated);selections.remove("baseScore");
        Map<Integer,Integer> clientTypes=new LinkedHashMap<>();
        java.util.function.IntConsumer add=ruleId->{Map<String,Object> rule=(Map<String,Object>)book.get(String.valueOf(ruleId));if(rule==null)throw invalid("unknown reference rule");clientTypes.put(((Number)rule.get("type")).intValue(),ruleId);};
        ((List<Number>)data.get("fixedRuleIds")).forEach(n->add.accept(n.intValue()));
        for(Map<String,Object> field:fields){
            String key=String.valueOf(field.get("key"));if("number".equals(field.get("control")))continue;
            Object value=selections.get(key);
            if("checkbox".equals(field.get("control"))&&field.get("options") instanceof List<?> options&&options.size()==1&&((Map<?,?>)options.getFirst()).get("value") instanceof Boolean){
                value=value instanceof Collection<?> c?!c.isEmpty():Boolean.TRUE.equals(value);selections.put(key,value);
                if(Boolean.FALSE.equals(value))continue;
            }
            for(Object item:value instanceof Collection<?> c?c:value==null?List.of():List.of(value)){
                try{
                    var byValue=(Map<String,Object>)bindings.get(key);var ids=(List<Number>)byValue.get(json.writeValueAsString(item));
                    if(ids==null)throw invalid("reference selection has no binding");ids.forEach(n->add.accept(n.intValue()));
                }catch(java.io.IOException error){throw new IllegalStateException(error);}
            }
        }
        List<Map<String,Object>> compositions=(List<Map<String,Object>>)data.get("compositions");int matched=0;
        for(var composition:compositions){
            Map<String,Object> when=(Map<String,Object>)composition.get("when");
            if(when.entrySet().stream().allMatch(e->Objects.equals(e.getValue(),selections.get(e.getKey())))){
                matched++;((List<Number>)composition.get("ruleIds")).forEach(n->add.accept(n.intValue()));
            }
        }
        if(matched!=1)throw HallError.bad("HALL_RULE_DEPENDENCY_INVALID","invalid Chengdu player/deck/hand composition");
        Set<Integer> requested=new HashSet<>(clientTypes.values());List<Integer> normalized=new ArrayList<>();Map<String,Object> types=new TreeMap<>();
        for(Map<String,Object> group:(List<Map<String,Object>>)data.get("groups")){
            List<Number> ids=(List<Number>)group.get("ruleIds");List<Integer> chosen=ids.stream().map(Number::intValue).filter(requested::contains).toList();
            if(Boolean.TRUE.equals(group.get("multi")))normalized.addAll(chosen);
            else if(!chosen.isEmpty())normalized.add(chosen.getFirst());
            else {int index=((Number)group.get("defaultIndex")).intValue();if(index<0||index>=ids.size())throw invalid("invalid reference group default");normalized.add(ids.get(index).intValue());}
        }
        for(int ruleId:normalized){Map<String,Object> rule=(Map<String,Object>)book.get(String.valueOf(ruleId));types.put(String.valueOf(rule.get("type")),rule);}
        Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("source",SOURCE);snapshot.put("gameId",game.id());snapshot.put("ruleIds",normalized);snapshot.put("valuesByType",types);snapshot.put("definitions",book);
        Map<String,Object> result=new LinkedHashMap<>();result.put("chengduReferenceRules",snapshot);result.put("scoreScale",100);
        Map<String,Object> identity=(Map<String,Object>)data.get("identity");
        result.put("gpsMinimumDistanceMeters",Integer.parseInt(String.valueOf(identity.getOrDefault("referenceGpsMinimumDistanceMeters","300"))));
        List<String> summary=new ArrayList<>();
        for(Map<String,Object> field:fields){
            if(Boolean.FALSE.equals(field.get("visible")))continue;
            Object choice=selections.get(String.valueOf(field.get("key")));
            if("number".equals(field.get("control"))){summary.add(field.get("label")+"："+choice);continue;}
            List<String> labels=new ArrayList<>();
            for(Map<String,Object> option:(List<Map<String,Object>>)field.get("options")){
                Object value=option.get("value");if(choice instanceof Collection<?> values?values.contains(value):Objects.equals(choice,value))labels.add(String.valueOf(option.get("label")));
            }
            if(!labels.isEmpty())summary.add(field.get("label")+"："+String.join("、",labels));
        }
        result.put("referenceRuleSummary",summary);
        result.put("autoReady",firstParameter(types,"54")==1);
        result.put("textChatEnabled",!types.containsKey("63"));result.put("interactionEnabled",!types.containsKey("75"));
        result.put("gpsAdmissionRequired",types.containsKey("61"));result.put("uniqueIpRequired",types.containsKey("62"));
        result.put("offlineDissolveSeconds",firstParameter(types,"51"));
        result.put("hostingMissThreshold",types.containsKey("71")?firstParameter(types,"71"):-1);
        BigDecimal base=new BigDecimal(String.valueOf(selections.get("baseScoreDisplay")));int minor=base.movePointRight(2).intValueExact();if(minor<=0)throw HallError.bad("HALL_RULE_VALUE_INVALID","baseScore must be positive");result.put("baseScore",minor);
        List<Number> member=(List<Number>)((Map<String,Object>)types.get("10")).get("array");List<Number> rounds=(List<Number>)((Map<String,Object>)types.get("8")).get("array");
        result.put(game.id()==2001?"playerCount":"playerNum",member.get(0));result.put(game.id()==2001?"roundCount":"setCount",rounds.get(0));
        result.put("payerMode","OWNER");return freeze(result);
    }
    private static List<Element> children(Element e,String name){List<Element> result=new ArrayList<>();for(var n=e.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element child&&child.getTagName().equals(name))result.add(child);return result;}
    private static int firstParameter(Map<String,Object> types,String type){
        if(!(types.get(type) instanceof Map<?,?> row)||!(row.get("array") instanceof List<?> array)||array.isEmpty())throw invalid("missing reference type "+type);
        return ((Number)array.getFirst()).intValue();
    }
    private static String required(Element e,String name){String value=e.getAttribute(name).trim();if(value.isEmpty())throw invalid("missing "+name);return value;}
    private static List<Integer> numbers(String text){return Arrays.stream(text.split("\\|")).map(Integer::parseInt).toList();}
    @SuppressWarnings("unchecked") private static <T>T freeze(T value){if(value instanceof Map<?,?> map){Map<String,Object> copy=new TreeMap<>();map.forEach((k,v)->copy.put(String.valueOf(k),freeze(v)));return (T)Collections.unmodifiableMap(copy);}if(value instanceof List<?> list)return (T)list.stream().map(ChengduReferenceConfiguration::freeze).toList();return value;}
    private static HallError invalid(String message){return new HallError(503,"HALL_XML_CONFIGURATION_INVALID",message);}
}
