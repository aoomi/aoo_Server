package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.MahjongBaseScore;
import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.ChengduPdkIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.Element;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Current XML groups are the source of UI choices and the pinned runtime projection. */
final class ChessGroupConfiguration {
    private static final String MAHJONG_SOURCE="NEWSERVER_CHENGDU_V1";
    static final String FORMAT="chess-groups-v1";
    static XmlGameConfigurationRepository.Game load(Path root,Element game,Map<Integer,Element> groups,Map<Integer,Element> definitions,ObjectMapper json,SharedOpeningRuleBook sharedOpening)throws Exception{
        long id=Long.parseLong(required(game,"gameId"));
        boolean kaoKao = XmlGameConfigurationRepository.isJintangKaoKao(id, game.getAttribute("gameCode"), game.getAttribute("playVersion"));
        String code=required(game,"gameCode"),play=required(game,"playVersion");
        var pdkVariant=ChengduPdkIdentity.find(id,code,play);
        boolean pdk=pdkVariant.isPresent() || ChengduPdkIdentity.legacy(id,code,play)
                || id==2003 && "liangshan2003".equals(code) && "liangshan2003-v1.0.0".equals(play);
        if (!kaoKao && !pdk && MahjongIdentity.find(id,code,play).isEmpty())
            throw invalid("group runtime is restricted to registered game identities");
        int fixedPlayers=MahjongIdentity.find(id,game.getAttribute("gameCode"),game.getAttribute("playVersion"))
                .map(MahjongIdentity::fixedPlayers).orElseGet(()->pdkVariant.map(ChengduPdkIdentity::players).orElse(0));
        int table=Integer.parseInt(required(game,"ruleDefinitionTable")),common=Integer.parseInt(required(game,"commonRuleTable"));
        if(common==5000)groups=sharedOpening.indexedGroups(game,groups,table==5200);
        Map<String,Object> book=new TreeMap<>();
        for(var e:definitions.entrySet())if(e.getKey()/10000==table||e.getKey()/10000==common
                &&!sharedOpening.isNewDefinitionForLegacyPlay(e.getKey(),groups)){
            var row=e.getValue();
            // Keep game-scoped definitions out of unrelated frozen rule books and source hashes.
            String onlyGame=row.getAttribute("onlyGameId");
            if(!onlyGame.isBlank() && Long.parseLong(onlyGame)!=id
                    && !(fixedPlayers>0 && Long.parseLong(onlyGame)==(pdk?2001:1000)))continue;
            book.put(e.getKey().toString(),Map.of("ruleId",e.getKey(),"type",Integer.parseInt(required(row,"runtimeType")),"xmlType",Integer.parseInt(required(row,"type")),"array",numbers(required(row,"array")),"memo",row.getAttribute("memo")));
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
                String unavailable=sharedOpening.unavailableReason(ids.get(i),game);
                var option=new LinkedHashMap<String,Object>(Map.of("value",i,"label",label,"ruleId",ids.get(i),
                        "parameters",rule.get("array"),"runtimeType",rule.get("type")));
                if(!unavailable.isEmpty()){
                    if(i==index)throw invalid("unavailable opening rule cannot be selected by default");
                    option.put("label",label+"（"+unavailable+"）");option.put("helpText",unavailable);option.put("disabled",true);
                }
                options.add(option);
            }
            int firstType=((Number)options.getFirst().get("runtimeType")).intValue();
            if(fixedPlayers>0 && options.stream().anyMatch(o->Integer.valueOf(10).equals(o.get("runtimeType")))){
                if(multi || options.stream().anyMatch(o->!Integer.valueOf(10).equals(o.get("runtimeType"))
                        || !(o.get("parameters") instanceof List<?> values) || values.size()!=(pdk?5:4)
                        || !Integer.valueOf(fixedPlayers).equals(values.getFirst())))
                    throw invalid("Chengdu split table contains another player count");
            }
            String title=switch(firstType){case 8->"局数";case 10->"人数与牌组";case 28->"底分";case 50->"房卡支付";case 51->"离线解散";case 52->"操作时间";case 54->"准备方式";case 64->"小结算";case 65->"进入方式";case 2->"自摸";case 7->"封顶";default->multi?"可选玩法":"玩法规则";};
            Map<String,Object> field=new LinkedHashMap<>();field.put("key",key);field.put("label",title);field.put("helpText",text);
            field.put("control",multi?"checkbox":"radio");field.put("visible",visible);field.put("disabled",!visible);field.put("order",fields.size());
            field.put("xmlGroupId",e.getKey());field.put("defaultIndex",index);field.put("isCheckBox",multi?0:1);field.put("options",options);
            field.put("defaultValue",multi?(index<0?List.of():List.of(index)):index);
            if(Boolean.parseBoolean(g.getAttribute("spectatorEntry"))) {
                if(multi || options.size()!=2 || options.stream().anyMatch(o->!Integer.valueOf(65).equals(o.get("runtimeType")))
                    || !List.of(0).equals(options.getFirst().get("parameters")) || !List.of(1).equals(options.getLast().get("parameters")))
                    throw invalid("invalid spectator entry configuration");
                field.put("spectatorEntry",true);
            }
            openingPresentation(g,ids,index,multi,field);
            fields.add(field);
            var row=new LinkedHashMap<String,Object>(Map.of("key",key,"ruleIds",ids,"visible",visible,"multi",multi));
            configureDingQueBySuitCount(g, ids, index, multi, book, row);
            if(!g.getAttribute("openReplacedByRuleId").isBlank()){
                if(multi||ids.size()!=1)throw invalid("opening replacement must target one fixed legacy rule");
                int replacement=Integer.parseInt(required(g,"openReplacedByRuleId"));
                if(ids.contains(replacement)
                        ||!Objects.equals(map(book.get(ids.getFirst().toString())).get("type"),map(book.get(Integer.toString(replacement))).get("type")))
                    throw invalid("opening replacement must be an existing rule of the same type");
                row.put("openReplacedByRuleId",replacement);
                field.put("openHidden",true);
            }
            rows.add(row);
        }
        if(fixedPlayers>0 && fields.stream().filter(f->f.get("options") instanceof List<?> choices
                && choices.getFirst() instanceof Map<?,?> choice && Integer.valueOf(10).equals(choice.get("runtimeType"))).count()!=1)
            throw invalid("Chengdu split table must have one table-shape group");
        for(var row:rows)if(row.containsKey("openReplacedByRuleId")&&fields.stream().noneMatch(field->
                field.get("openFixedRuleIds") instanceof List<?> fixed&&fixed.contains(row.get("openReplacedByRuleId"))))
            throw invalid("opening replacement must be fixed in another rule group");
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
        for(var field:fields)if(Boolean.TRUE.equals(field.get("spectatorEntry")))
            ui.put("spectatorEntry",Map.of("fieldKey",field.get("key"),"unavailableValue",0,"availableValue",1));
        if(kaoKao || pdk || (greatestOptionParameter(fields,8)<=MahjongBaseScore.MAX_ROUNDS
                && greatestOptionParameter(fields,10)<=MahjongBaseScore.MAX_PLAYERS)){
            // Both compiled providers use hundredths. Keep signed XML choices—including
            // type 28—unchanged for older clients, templates and pinned snapshots.
            ui.put(RoomBaseScore.UI_KEY,RoomBaseScore.input());
        }
        for(String key:List.of("bundle","scene","smallSettleTemplate","bigSettleTemplate"))ui.put(key,required(game,key));
        Map<String,Object> config=new LinkedHashMap<>(catalog);config.put("xmlGroupData",data);config.put("referenceMode",kaoKao?"JINTANG_KAOKAO_V1":MAHJONG_SOURCE);config.put("rules",schema);config.put("ui",ui);config.put("sourceHash",hash);config.put("cacheEpoch",catalog.get("indexGeneration"));config.put("components",json.readValue(required(game,"componentsJson"),Object.class));config.put("bundleHash",required(game,"bundleHash"));
        for(String key:List.of("snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))config.put(key,required(game,key));
        return new XmlGameConfigurationRepository.Game(freeze(catalog),freeze(config),Map.of(),required(game,"endpoint"),required(game,"compatibilityFloor"),hash);
    }
    /** Opening presentation is supplemental: never shift zero-based published candidate indices. */
    private static void openingPresentation(Element group,List<Integer> ids,int index,boolean multi,Map<String,Object> field){
        var hidden=openingRuleIds(group,ids,"openHiddenRuleIds");
        var fixed=openingRuleIds(group,ids,"openFixedRuleIds");
        var optionalDefaults=openingRuleIds(group,ids,"openDefaultRuleIds");
        if(!optionalDefaults.isEmpty()&&(!multi||!group.getAttribute("show").equals("1")
                ||!Collections.disjoint(optionalDefaults,hidden)||!Collections.disjoint(optionalDefaults,fixed)
                ||!(field.get("options") instanceof List<?> options)
                ||optionalDefaults.stream().anyMatch(id->Boolean.TRUE.equals(map(options.get(ids.indexOf(id))).get("disabled")))))
            throw invalid("invalid default opening selections for "+group.getAttribute("sid"));
        String title=group.getAttribute("openTitle").trim();
        if(!Collections.disjoint(hidden,fixed)
                ||(!multi&&!fixed.isEmpty()&&(fixed.size()!=1||!Objects.equals(fixed.getFirst(),ids.get(index))))
                ||(!multi&&index>=0&&hidden.contains(ids.get(index))))
            throw invalid("invalid opening rule presentation for "+group.getAttribute("sid"));
        if(!title.isEmpty()) field.put("openTitle",title);
        if(!hidden.isEmpty()) field.put("openHiddenRuleIds",hidden);
        if(!group.getAttribute("openOptInRuleId").isBlank()){
            int optIn=Integer.parseInt(required(group,"openOptInRuleId"));
            if(!multi||index!=-1||!ids.contains(optIn)||!hidden.isEmpty()||!fixed.isEmpty()||!optionalDefaults.isEmpty())
                throw invalid("opening opt-in must have an existing rule and no initial selection");
            field.put("openOptInRuleId",optIn);
        }
        String linkage=group.getAttribute("openLinkedRules").trim();
        if(!linkage.isEmpty()){
            List<Map<String,Object>> combined=new ArrayList<>();
            Set<Integer> seen=new HashSet<>();
            for(String entry:linkage.split(";",-1)){
                String[] pair=entry.split(":",2);
                if(!multi||pair.length!=2||pair[1].isBlank())throw invalid("invalid linked opening rules");
                var linked=numbers(pair[0]);
                if(linked.size()!=2||!ids.containsAll(linked)||!Collections.disjoint(hidden,linked)
                        ||!Collections.disjoint(fixed,linked)||!linked.stream().allMatch(seen::add)
                        ||(!Collections.disjoint(optionalDefaults,linked)&&!optionalDefaults.containsAll(linked)))
                    throw invalid("invalid linked opening rule IDs");
                combined.add(Map.of("ruleIds",linked,"label",pair[1].trim()));
            }
            field.put("openLinkedRules",combined);
        }
        if(!fixed.isEmpty())field.put("openFixedRuleIds",fixed);
        if(multi&&(!fixed.isEmpty()||!optionalDefaults.isEmpty())){
            Set<Integer> defaults=new TreeSet<>();
            if(index>=0)defaults.add(index);
            fixed.forEach(id->defaults.add(ids.indexOf(id)));
            optionalDefaults.forEach(id->defaults.add(ids.indexOf(id)));
            field.put("defaultValue",List.copyOf(defaults));
        }
    }
    private static List<Integer> openingRuleIds(Element group,List<Integer> ids,String attribute){
        String value=group.getAttribute(attribute).trim();
        if(value.isEmpty())return List.of();
        var selected=numbers(value);
        if(new HashSet<>(selected).size()!=selected.size()||!ids.containsAll(selected))
            throw invalid("invalid "+attribute+" for "+group.getAttribute("sid"));
        return selected;
    }
    @SuppressWarnings("unchecked") static Map<String,Object> normalize(XmlGameConfigurationRepository.Game game,Map<String,Object> submitted){
        if(submitted.containsKey(RoomBaseScore.RUNTIME_VALUE_KEY))
            throw HallError.bad("HALL_RULE_UNKNOWN_FIELD","baseScore is an authoritative runtime value");
        Map<String,Object> xmlChoices=new LinkedHashMap<>(submitted);
        OptionalInt displayBase=OptionalInt.empty();
        if (advertisesBaseScore(game.configuration())) {
            displayBase=RoomBaseScore.readDisplayInput(submitted);
            xmlChoices.remove(RoomBaseScore.REQUEST_KEY);
            // Existing clients can still send the signed type-28 choice.
            // A new/default request uses the shared display default, not an
            // implicit conversion of a caller's old scoring field.
            if (displayBase.isEmpty()&&!hasLegacyBaseSelection(game.configuration(),submitted))
                displayBase=OptionalInt.of(RoomBaseScore.DEFAULT_MINOR);
        }
        var selected=LobbyRoomRuleSchemaValidator.validate(game.configuration().get("rules"),xmlChoices,game.id(),game.playVersion());
        var data=map(game.configuration().get("xmlGroupData"));var book=map(data.get("definitions"));Map<String,Object> types=new TreeMap<>();List<Integer> ids=new ArrayList<>();List<String> summary=new ArrayList<>();
        var groups=(List<Map<String,Object>>)data.get("groups");
        int deckSuits = configuredDeckSuits(groups, selected, book);
        // New Chengdu menus own exchange in a separate radio. The old slot
        // stays reserved for positional templates and is never applied twice.
        boolean standaloneExchange=MahjongIdentity.find(game.id(),game.catalog().get("gameCode"),game.playVersion()).isPresent() && groups.stream().anyMatch(group ->
                "xmlGroup_10000030".equals(group.get("key")) && Boolean.FALSE.equals(group.get("multi"))
                && List.of(51001101,51001102).equals(group.get("ruleIds")));
        Set<Integer> openingReplacements=new HashSet<>();
        if(groups.stream().anyMatch(group->group.containsKey("openReplacedByRuleId")))
            for(var group:groups)openingReplacements.addAll(selectedRuleIds(group,selected));
        for(var group:groups){
            // Do not reinterpret old indices. The new explicit selection supersedes
            // the legacy fallback only in the authored revision that declares it.
            if(openingReplacements.contains(group.get("openReplacedByRuleId")))continue;
            for(int selectedId:selectedRuleIds(group,selected)){
                if(standaloneExchange && selectedId==51001101 && "xmlGroup_10000011".equals(group.get("key")))continue;
                int id = group.get("dingQueAtSuitCount") instanceof Number required && required.intValue() != deckSuits
                        ? ((Number) group.get("dingQueFallbackRuleId")).intValue() : selectedId;
                var row=map(book.get(Integer.toString(id)));String type=String.valueOf(row.get("type"));
                Object previous=types.putIfAbsent(type,row);if(previous!=null&&!previous.equals(row))throw HallError.bad("HALL_RULE_VALUE_INVALID","同一规则类型不能同时选择不同选项："+row.get("memo"));
                ids.add(id);if(Boolean.TRUE.equals(group.get("visible")))
                    summary.add(displayBase.isPresent()&&"28".equals(type)?"底分："+RoomBaseScore.display(displayBase.getAsInt()):String.valueOf(row.get("memo")));
            }
        }
        int players=parameter(types,"10",0),rounds=parameter(types,"8",0),base=parameter(types,"28",0);
        String key=Integer.toString(Math.addExact(Math.multiplyExact(players,100),rounds));Object cost=map(data.get("roomCardCosts")).get(key);
        if(cost==null)throw HallError.bad("HALL_ROOM_CARD_PRICE_MISSING","房卡表未配置人数和局数组合："+key);
        boolean pdk=game.id()==2001||game.id()==2003
                || ChengduPdkIdentity.find(game.id(),game.catalog().get("gameCode"),game.playVersion()).isPresent();
        Map<String,Object> result=new LinkedHashMap<>();
        boolean kaoKao=XmlGameConfigurationRepository.isJintangKaoKao(game.id(),game.catalog().get("gameCode"),game.playVersion());
        if(pdk || kaoKao)result.put(kaoKao?"_kaokaoOpeningV1":"_pdkOpeningV1", Map.of("gameCode",game.catalog().get("gameCode"),
                "releaseId",game.catalog().get("releaseId").toString(),"indexGeneration",game.catalog().get("indexGeneration").toString(),
                "regionCode",game.catalog().get("classificationRegionCode"),"sourceHash",game.sourceHash(),
                "valuesByType",types,"definitions",book));
        else result.put(com.aoo.bcg.gamespi.MahjongIdentity.REFERENCE_RULES,Map.of("source",MAHJONG_SOURCE,"gameId",game.id(),"ruleIds",ids,"valuesByType",types,"definitions",book));result.put("referenceRuleSummary",summary);
        if(displayBase.isPresent())result.putAll(RoomBaseScore.lockedValues(displayBase.getAsInt()));
        else {
            result.put(RoomBaseScore.RUNTIME_SCALE_KEY,RoomBaseScore.SCALE);
            result.put(RoomBaseScore.RUNTIME_VALUE_KEY,Math.multiplyExact(base,RoomBaseScore.SCALE));
        }
        result.put(pdk || kaoKao?"playerCount":"playerNum",players);result.put(pdk || kaoKao?"roundCount":"setCount",rounds);
        result.put("autoReady",parameter(types,"54",0)==1);result.put("offlineDissolveSeconds",parameter(types,"51",0));result.put("hostingMissThreshold",types.containsKey("71")?parameter(types,"71",0):-1);
        result.put("textChatEnabled",!types.containsKey("63"));result.put("interactionEnabled",!types.containsKey("75"));result.put("gpsAdmissionRequired",types.containsKey("61"));result.put("uniqueIpRequired",types.containsKey("62"));result.put("gpsMinimumDistanceMeters",300);
        result.put("payerMode","OWNER");result.put("xmlRoomCardKey",Integer.parseInt(key));result.put("xmlRoomCardCost",cost);return freeze(result);
    }
    private static void configureDingQueBySuitCount(Element group, List<Integer> ids, int index, boolean multi,
                                                    Map<String,Object> book, Map<String,Object> row) {
        String configured = group.getAttribute("dingQueAtSuitCount").trim();
        if (configured.isEmpty()) return;
        List<Integer> noDeclaration = new ArrayList<>();
        if (!configured.equals("3") || multi) throw invalid("定缺房数规则配置无效");
        for (int id : ids) {
            var candidate = map(book.get(Integer.toString(id)));
            if (!Objects.equals(candidate.get("type"), 1)) throw invalid("房数限制只适用于缺门规则");
            if (List.of(0).equals(candidate.get("array"))) noDeclaration.add(id);
        }
        if (noDeclaration.size() != 1
                || !List.of(2).equals(map(book.get(Integer.toString(ids.get(index)))).get("array")))
            throw invalid("缺门规则必须配置一个不缺选项和默认定缺");
        row.put("dingQueAtSuitCount", 3);
        row.put("dingQueFallbackRuleId", noDeclaration.getFirst());
    }

    private static int configuredDeckSuits(List<Map<String,Object>> groups, Map<String,Object> selected,
                                           Map<String,Object> book) {
        // Older releases and already-locked room values do not gain this policy
        // implicitly. Only a published XML group declaring it is normalized.
        if (groups.stream().noneMatch(group -> group.containsKey("dingQueAtSuitCount"))) return 0;
        var candidates = groups.stream().flatMap(group -> selectedRuleIds(group, selected).stream())
                .map(id -> map(book.get(Integer.toString(id))))
                .filter(row -> Objects.equals(row.get("type"), 10)).distinct().toList();
        if (candidates.size() != 1) throw invalid("无法确定麻将组合的房数");
        int suits = parameter(Map.of("10", candidates.getFirst()), "10", 3);
        if (suits < 1 || suits > 3) throw invalid("麻将组合房数必须为1至3");
        return suits;
    }

    private static List<Integer> selectedRuleIds(Map<String,Object> group,Map<String,Object> selected){
        var candidates=(List<?>)group.get("ruleIds");
        Object raw=selected.get(String.valueOf(group.get("key")));
        Collection<?> indexes=raw instanceof Collection<?> c?c:List.of(raw);
        return indexes.stream().map(index->(Integer)candidates.get(((Number)index).intValue())).toList();
    }
    static boolean advertisesBaseScore(Map<String,Object> configuration) {
        Object id=configuration.get("gameId");
        Map<String,Object> ui=map(configuration.get("ui"));
        return id instanceof Number game && (game.longValue()==2001 || game.longValue()==2003
                || XmlGameConfigurationRepository.isJintangKaoKao(game.longValue(),configuration.get("gameCode"),configuration.get("playVersion"))
                || ChengduPdkIdentity.find(game.longValue(), configuration.get("gameCode"), configuration.get("playVersion")).isPresent()
                || MahjongIdentity.find(game.longValue(), configuration.get("gameCode"), configuration.get("playVersion")).isPresent())
                && FORMAT.equals(ui.get("xmlGroupFormat"))
                && RoomBaseScore.REQUEST_KEY.equals(map(ui.get(RoomBaseScore.UI_KEY)).get("key"));
    }
    private static boolean hasLegacyBaseSelection(Map<String,Object> configuration,Map<String,Object> submitted) {
        Object raw=map(configuration.get("rules")).get("fields");
        return raw instanceof List<?> fields&&fields.stream().map(ChessGroupConfiguration::map)
                .anyMatch(field -> submitted.containsKey(field.get("key"))
                    &&field.get("options") instanceof List<?> options
                    &&options.stream().map(ChessGroupConfiguration::map)
                        .anyMatch(option -> Objects.equals(option.get("runtimeType"),28)));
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
