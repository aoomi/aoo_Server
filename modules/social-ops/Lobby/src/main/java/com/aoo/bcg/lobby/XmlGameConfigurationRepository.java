package com.aoo.bcg.lobby;

import com.aoo.bcg.common.config.RuntimeConfigKey;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.Element;
import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.ChengduPdkIdentity;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** An immutable, explicitly mapped view of the NewServer sample tables. No SQL is used here. */
public final class XmlGameConfigurationRepository {
    public record Game(Map<String,Object> catalog, Map<String,Object> configuration,
                       Map<String,Map<Integer,Map<String,Object>>> assignments,
                       String endpoint, String compatibilityFloor, String sourceHash) {
        public long id() { return ((Number)catalog.get("gameId")).longValue(); }
        public String playVersion() { return String.valueOf(catalog.get("playVersion")); }
        public String region() { return String.valueOf(catalog.get("classificationRegionCode")); }
        @Override public String endpoint() {
            if(endpoint.matches("\\$\\{[A-Z][A-Z0-9_]*}")){
                String variable=endpoint.substring(2,endpoint.length()-1);
                String resolved=System.getenv(variable);
                if(resolved==null||resolved.isBlank())throw invalid("missing deployment route "+variable);
                return resolved;
            }
            return endpoint;
        }
    }

    private final ObjectMapper json;
    private final Map<Long,Game> games;
    private final SharedOpeningRuleBook sharedOpeningRules;

    /** Explicit rollout switch; never falls back to SQL after an XML load error. */
    public static boolean enabled() {
        return "xml".equals(System.getProperty(RuntimeConfigKey.HALL_CONFIGURATION_SOURCE.canonicalName(),System.getenv().getOrDefault("HALL_CONFIGURATION_SOURCE","database")));
    }
    /** Kept for room-authority binaries that route XML-backed room snapshots. */
    public static boolean migratedGame(long gameId) {
        return gameId == 1000 || gameId == 2001 || gameId == 2003 || gameId == 2999 || gameId == 3000;
    }
    public static XmlGameConfigurationRepository configured(ObjectMapper json) {
        String mode=System.getProperty(RuntimeConfigKey.HALL_CONFIGURATION_SOURCE.canonicalName(),System.getenv().getOrDefault("HALL_CONFIGURATION_SOURCE","database"));
        if(mode.equals("database"))return null;
        if(!mode.equals("xml"))throw invalid("configuration source must be xml or database");
        Path samples=configuredSamples();
        String mapping=System.getProperty(RuntimeConfigKey.HALL_XML_MAPPING.canonicalName(),System.getenv().getOrDefault("HALL_XML_MAPPING",defaultGameTable(samples).toString()));
        return new XmlGameConfigurationRepository(samples,Path.of(mapping),json);
    }

    private static Path configuredSamples(){
        return Path.of(System.getProperty(RuntimeConfigKey.HALL_XML_SAMPLES.canonicalName(),System.getenv().getOrDefault("HALL_XML_SAMPLES","config/xml")));
    }

    SharedOpeningRuleBook sharedOpeningRules(){return sharedOpeningRules;}

    /** DB-published games also get the 5000 display policy, without changing their validator. */
    static SharedOpeningRuleBook configuredOpeningPresentation(){return openingPresentationFrom(configuredSamples());}
    static SharedOpeningRuleBook openingPresentationFrom(Path root){
        if(!Files.isDirectory(root))return new SharedOpeningRuleBook(null,Map.of());
        try(var files=Files.list(root)){
            var tables=files.filter(Files::isRegularFile)
                    .filter(path->path.getFileName().toString().matches("chessRule_5000(?:_[^/]+)?\\.xml")).toList();
            if(tables.isEmpty())return new SharedOpeningRuleBook(null,Map.of());
            if(tables.size()!=1)throw invalid("duplicate common rule table 5000");
            var shared=read(tables.getFirst());
            return new SharedOpeningRuleBook(shared,index(shared,"rule key"));
        }catch(HallError error){throw error;}
        catch(Exception error){throw new IllegalStateException("cannot load 5000 opening presentation",error);}
    }

    private static Path defaultGameTable(Path root) {
        Path current=root.resolve("chessGame_1_allgame.xml");
        return Files.isRegularFile(current)?current:root.resolve("chessGame_5.xml");
    }
    private static Path tableFile(Path root,String name,int id)throws Exception {
        try(var files=Files.list(root)) {
            var matches=files.filter(p->Files.isRegularFile(p)&&p.getFileName().toString().matches(name+"_"+id+"(?:_[^/]+)?\\.xml")).toList();
            if(matches.size()!=1)throw invalid("expected one "+name+" table "+id);
            return matches.get(0);
        }
    }

    public XmlGameConfigurationRepository(Path samples, Path mapping, ObjectMapper json) {
        this.json=Objects.requireNonNull(json);
        try {
            Path root=samples.toRealPath();
            Map<Integer,Element> legacy=index(read(defaultGameTable(root)),"game key");
            Map<Integer,Element> rules=new LinkedHashMap<>();
            Element sharedOpeningRoot=null;
            try(var files=Files.list(root)) {
                for(Path file:files.filter(p->p.getFileName().toString().matches("chessRule_\\d+(?:_[^/]+)?\\.xml")).sorted().toList()){
                    Element tableRoot=read(file);
                    if(file.getFileName().toString().matches("chessRule_5000(?:_[^/]+)?\\.xml")){
                        if(sharedOpeningRoot!=null)throw invalid("duplicate common rule table 5000");
                        sharedOpeningRoot=tableRoot;
                    }
                    for(var entry:index(tableRoot,"rule key").entrySet())
                        if(rules.putIfAbsent(entry.getKey(),entry.getValue())!=null)throw invalid("duplicate rule key "+entry.getKey());
                }
            }
            var sharedOpening=new SharedOpeningRuleBook(sharedOpeningRoot,rules);
            sharedOpeningRules=sharedOpening;
            Map<Long,Game> loaded=new LinkedHashMap<>();
            Set<Integer> mappedLegacy=new HashSet<>();
            Element mappingRoot=read(mapping);
            List<Element> entries=new ArrayList<>();
            for(var node=mappingRoot.getFirstChild();node!=null;node=node.getNextSibling())
                if(node instanceof Element entry && (entry.getTagName().equals("game")
                        || entry.getTagName().equals("sample") && entry.hasAttribute("gameId"))) entries.add(entry);
            for(Element entry:entries) {
                if(entry.hasAttribute("isActive")?!"1".equals(entry.getAttribute("isActive")):!bool(entry,"enabled"))continue;
                int oldKey=integer(entry,entry.hasAttribute("legacyKey")?"legacyKey":"key");
                boolean split = splitChengdu(entry,oldKey);
                if((!split || entry.getTagName().equals("sample")) && !mappedLegacy.add(oldKey))throw invalid("duplicate legacy mapping "+oldKey);
                Element old=legacy.get(oldKey);
                if(old==null)throw invalid("unknown legacy game "+oldKey);
                if(oldKey!=integer(old,"area")*10000+integer(old,"type"))throw invalid("legacy identity mismatch "+oldKey);
                Game game=load(root,entry,old,rules,sharedOpening);
                if(loaded.putIfAbsent(game.id(),game)!=null)throw invalid("duplicate gameId "+game.id());
            }
            if(loaded.isEmpty())throw invalid("no enabled, fully mapped games; complete game-mapping.xml before enabling XML mode");
            games=Collections.unmodifiableMap(loaded);
        } catch(HallError error) { throw error; }
        catch(Exception error) { throw new IllegalStateException("cannot load NewServer XML configuration",error); }
    }

    static boolean splitChengdu(Element entry,int legacyKey) {
        if (!entry.hasAttribute("fixedPlayers")) return false;
        long id=Long.parseLong(required(entry,"gameId"));
        if(CxXmlRules.matches(id,entry.getAttribute("gameCode"),entry.getAttribute("playVersion"))){
            if(legacyKey!=10006||integer(entry,"ruleTable")!=2999||integer(entry,"fixedPlayers")!=8
                    ||integer(entry,"roomCardTable")!=7999||!"poker:cx".equals(entry.getAttribute("familyCode")))
                throw invalid("invalid CX mapping");
            return false;
        }
        var pdk=ChengduPdkIdentity.find(id,entry.getAttribute("gameCode"),entry.getAttribute("playVersion"));
        if(pdk.isPresent()) {
            var identity=pdk.get();
            if(legacyKey!=10005 || integer(entry,"ruleTable")!=identity.table() || integer(entry,"fixedPlayers")!=identity.players()
                    || integer(entry,"roomCardTable")!=7000 || !ChengduPdkIdentity.FAMILY.equals(entry.getAttribute("familyCode"))
                    || !ChengduPdkIdentity.REGION.equals(entry.getAttribute("classificationRegionCode"))
                    || !"CITY".equals(entry.getAttribute("regionScope"))
                    || !ChessGroupConfiguration.FORMAT.equals(entry.getAttribute("format")))
                throw invalid("invalid Chengdu PDK split configuration");
            return true;
        }
        var identity=MahjongIdentity.find(id,entry.getAttribute("gameCode"),entry.getAttribute("playVersion"))
                .filter(value->value.fixedPlayers()>0).orElseThrow(()->invalid("unrecognized Chengdu split identity"));
        if (legacyKey!=10001 || integer(entry,"ruleTable")!=id || integer(entry,"fixedPlayers")!=identity.fixedPlayers()
                || integer(entry,"roomCardTable")!=6000 || !MahjongIdentity.FAMILY.equals(entry.getAttribute("familyCode"))
                || !MahjongIdentity.REGION.equals(entry.getAttribute("classificationRegionCode"))
                || !"CITY".equals(entry.getAttribute("regionScope"))
                || !ChessGroupConfiguration.FORMAT.equals(entry.getAttribute("format")))
            throw invalid("invalid Chengdu split configuration");
        return true;
    }

    public List<Map<String,Object>> catalog(String region,String clientVersion) {
        String requested=Objects.requireNonNull(region).trim();
        return games.values().stream().filter(g->requested.equals("ALL")||g.region().equals("GLOBAL")
                ||g.region().equals(requested)||g.region().startsWith(requested+"-"))
                .filter(g->compatible(clientVersion,g.compatibilityFloor())).map(Game::catalog).toList();
    }
    /** A create-route selection comes from the configured workbook, not a reserved numeric range. */
    public static boolean xmlOpening(XmlGameConfigurationRepository xml,long id,String version){
        boolean active=xml!=null&&xml.selects(id,version);
        if(id==2999 && (!active || !CxXmlRules.matches(id,xml.games.get(id).catalog().get("gameCode"),version)))
            throw new HallError(503,"CX_XML_RULES_UNAVAILABLE","扯旋玩法配置未启用或版本不匹配");
        return active;
    }
    public boolean selects(long gameId, String playVersion) {
        Game game = games.get(gameId);
        return game != null && game.playVersion().equals(playVersion);
    }

    static boolean isJintangKaoKao(long id, Object code, Object version) {
        return id == 3000 && "jintang3000".equals(code) && "jintang3000-v1.0.0".equals(version);
    }

    public static boolean isPinnedXmlIdentity(long gameId, Object code, Object playVersion) {
        return ChengduPdkIdentity.legacy(gameId,code,playVersion) || ChengduPdkIdentity.find(gameId,code,playVersion).isPresent()
                || gameId == 2003 && "liangshan2003".equals(code) && "liangshan2003-v1.0.0".equals(playVersion)
                || isJintangKaoKao(gameId, code, playVersion)
                || CxXmlRules.matches(gameId,code,playVersion)
                || MahjongIdentity.find(gameId, code, playVersion).isPresent();
    }

    public Game require(long id,String region,String play,String clientVersion) {
        Game game=games.get(id);
        if(game==null||!game.playVersion().equals(play)||(region!=null&&!region.isBlank()&&!game.region().equals(region)))
            throw HallError.notFound("XML game configuration not found");
        if(!compatible(clientVersion,game.compatibilityFloor()))throw new HallError(409,"HALL_CLIENT_UPGRADE_REQUIRED","client version is incompatible");
        return game;
    }

    public List<Map<String,Object>> filters(String clientVersion) {
        Map<String,Map<String,Object>> regions=new LinkedHashMap<>();
        regions.put("ALL",Map.of("regionCode","ALL","regionType","ALL","displayName","全部玩法","depth",0));
        for(Game game:games.values())if(compatible(clientVersion,game.compatibilityFloor())) {
            var c=game.catalog();
            regions.putIfAbsent(game.region(),Map.of("regionCode",game.region(),"displayName",c.get("classificationName"),
                    "regionType",c.get("regionType"),"depth",game.region().split("-").length,"path",game.region()));
        }
        return List.copyOf(regions.values());
    }

    @SuppressWarnings("unchecked")
    public Map<String,Object> normalize(Game game,Map<String,Object> submitted) {
        var common=sharedOpeningRules.restrictions().select(game.id(),game.catalog().get("gameCode"),game.playVersion(),
                (Map<String,Object>)game.configuration().get("ui"),true,submitted);
        return common.lock(normalizeRegional(game,common.regional()));
    }

    private Map<String,Object> normalizeRegional(Game game,Map<String,Object> submitted) {
        if(game.configuration().containsKey("xmlGroupData"))return ChessGroupConfiguration.normalize(game,submitted);
        Map<String,Object> selected=LobbyRoomRuleSchemaValidator.validate(game.configuration().get("rules"),submitted,game.id(),game.playVersion());
        if(game.assignments().isEmpty()){
            Map<?,?> schema=(Map<?,?>)game.configuration().get("rules");
            boolean supportsBase=((List<?>)schema.get("fields")).stream().anyMatch(f->f instanceof Map<?,?> row&&"baseScore".equals(row.get("key")));
            if(submitted.containsKey("baseScore")&&!supportsBase)throw HallError.bad("HALL_RULE_UNKNOWN_FIELD","baseScore is not supported by this XML configuration");
            if(!supportsBase){selected=new LinkedHashMap<>(selected);selected.remove("baseScore");}
            Map<String,Object> result=new LinkedHashMap<>();
            if(game.configuration().get("runtimeDefaults") instanceof Map<?,?> defaults)defaults.forEach((k,v)->result.put(String.valueOf(k),v));
            result.putAll(selected);
            if(CxXmlRules.matches(game.id(),game.catalog().get("gameCode"),game.playVersion())&&result.containsKey("cxCycle"))
                CxXmlRules.normalize(result);
            return Collections.unmodifiableMap(result);
        }
        Map<String,Object> runtime=new LinkedHashMap<>();
        for(var field:game.assignments().entrySet()) {
            Object value=selected.get(field.getKey());
            Collection<?> values=value instanceof Collection<?> list?list:value==null?List.of():List.of(value);
            for(Object raw:values) {
                Map<String,Object> setters=field.getValue().get(Integer.parseInt(String.valueOf(raw)));
                if(setters==null)throw invalid("unmapped selected rule "+raw);
                for(var setter:setters.entrySet()) {
                    if(runtime.containsKey(setter.getKey())&&!Objects.equals(runtime.get(setter.getKey()),setter.getValue()))
                        throw HallError.bad("HALL_RULE_VALUE_INVALID","conflicting XML assignments for "+setter.getKey());
                    runtime.put(setter.getKey(),setter.getValue());
                }
            }
        }
        // The existing public contract permits a separate base-score input. Its runtime value
        // must still be explicitly assigned by XML; do not silently bypass XML constraints.
        if(submitted.containsKey("baseScore")&&!Objects.equals(submitted.get("baseScore"),runtime.get("baseScore")))
            throw HallError.bad("HALL_RULE_VALUE_INVALID","baseScore must match the selected XML rule");
        return Collections.unmodifiableMap(runtime);
    }

    private Game load(Path root,Element mapping,Element old,Map<Integer,Element> rules,SharedOpeningRuleBook sharedOpening)throws Exception {
        long id=Long.parseLong(required(mapping,"gameId"));
        if(id<=0)throw invalid("gameId must be positive");
        String code=required(mapping,mapping.hasAttribute("gameCode")?"gameCode":"code"), play=required(mapping,"playVersion");
        int oldKey=integer(old,"key");
        int table=splitChengdu(mapping,oldKey)?integer(mapping,"ruleTable")
                :old.hasAttribute("ruleTable")?integer(old,"ruleTable"):integer(old,"area")*100+integer(old,"type")*10;
        Path groupFile=tableFile(root,"chessAreaRule",table);
        Map<Integer,Element> groups=index(read(groupFile),"group key");
        if(CxXmlRules.matches(id,code,play)&&table==2999){
            var costs=index(read(tableFile(root,"chessRoomCardCost",7999)),"CX room card key");
            if(costs.size()!=1 || !costs.containsKey(1))throw invalid("missing CX carry policy");
            var policy=costs.get(1);
            if(!"carryScore".equals(required(policy,"costMode"))||!"ceil".equals(required(policy,"rounding"))
                    ||integer(policy,"scorePerStep")<=0||integer(policy,"roomCardNum")<0
                    ||!Set.of("0","1").contains(required(policy,"freePeriodExempt")))
                throw invalid("invalid CX carry policy");
            if(policy.hasAttribute("freeStart")||policy.hasAttribute("freeEnd")){
                var start=java.time.Instant.parse(required(policy,"freeStart"));
                if(!start.isBefore(java.time.Instant.parse(required(policy,"freeEnd"))))throw invalid("invalid CX free period");
            }
            return loadNative(mapping,old,groups,rules,sharedOpening,new TreeMap<>(attributes(policy)));
        }
        if(ChessGroupConfiguration.FORMAT.equals(mapping.getAttribute("format")))return ChessGroupConfiguration.load(root,mapping,groups,rules,json,sharedOpening);
        if(mapping.hasAttribute("format")&&mapping.getAttribute("format").equals("native-fields-v1"))
            return loadNative(mapping,old,groups,rules,sharedOpening,Map.of());
        Map<Integer,Element> mappedGroups=new LinkedHashMap<>();
        for(Element group:children(mapping,"group"))if(mappedGroups.putIfAbsent(integer(group,"id"),group)!=null)throw invalid("duplicate group mapping");
        if(!mappedGroups.keySet().equals(groups.keySet()))throw invalid("every XML group must be mapped exactly once for "+code);
        Map<String,Map<Integer,Map<String,Object>>> assignments=new LinkedHashMap<>();
        List<Map<String,Object>> fields=new ArrayList<>();
        List<Object> source=new ArrayList<>();
        source.add(attributes(old));source.add(attributes(mapping));
        for(var row:groups.entrySet()) {
            Element group=row.getValue(), gm=mappedGroups.get(row.getKey());
            String key=required(gm,"key");
            if(key.equals("baseScore")||key.equals("roomEndSelection"))throw invalid("reserved selection field "+key);
            Map<Integer,Element> optionMaps=new LinkedHashMap<>();
            for(Element option:children(gm,"option"))if(optionMaps.putIfAbsent(integer(option,"ruleId"),option)!=null)throw invalid("duplicate option mapping");
            List<Integer> ids=Arrays.stream(required(group,"rule").split("\\|")).map(Integer::parseInt).toList();
            if(new HashSet<>(ids).size()!=ids.size()||!optionMaps.keySet().equals(new HashSet<>(ids)))throw invalid("every option must be mapped exactly once for group "+row.getKey());
            boolean multi=bool(group,"isCheckBox");
            int defaultIndex=integer(group,"defaultIndex");
            if(defaultIndex < -1||defaultIndex>=ids.size()||!multi&&defaultIndex<0)throw invalid("invalid defaultIndex for group "+row.getKey());
            Map<Integer,Map<String,Object>> settersById=new LinkedHashMap<>();
            List<Map<String,Object>> options=new ArrayList<>();
            for(int ruleId:ids) {
                Element rule=rules.get(ruleId), om=optionMaps.get(ruleId);
                if(rule==null)throw invalid("missing referenced rule "+ruleId);
                if(om.hasAttribute("expectedArray")&&!om.getAttribute("expectedArray").equals(rule.getAttribute("array")))
                    throw invalid("legacy array changed; review option mapping "+ruleId);
                if(om.hasAttribute("expectedType")&&!om.getAttribute("expectedType").equals(rule.getAttribute("type")))
                    throw invalid("legacy type changed; review option mapping "+ruleId);
                Map<String,Object> setters=new LinkedHashMap<>();
                for(Element setter:children(om,"set")) {
                    String target=required(setter,"key");
                    Object value;
                    if(setter.hasAttribute("arrayIndex")){
                        if(setter.hasAttribute("json"))throw invalid("choose arrayIndex or json, not both");
                        String[] array=required(rule,"array").split("\\|",-1);
                        int position=integer(setter,"arrayIndex");
                        if(position<0||position>=array.length)throw invalid("arrayIndex outside legacy array for "+ruleId);
                        value=Integer.parseInt(array[position]);
                    }else{
                        if(!om.hasAttribute("expectedArray")||!om.hasAttribute("expectedType"))
                            throw invalid("literal assignments require expectedArray and expectedType for "+ruleId);
                        value=json.readValue(required(setter,"json"),Object.class);
                    }
                    if(value==null||setters.putIfAbsent(target,value)!=null)throw invalid("null or duplicate assignment "+target);
                }
                if(setters.isEmpty())throw invalid("missing runtime assignments for rule "+ruleId);
                settersById.put(ruleId,freeze(setters));
                String label=om.hasAttribute("label")?required(om,"label"):required(rule,"memo");
                options.add(Map.of("value",ruleId,"label",label));
                source.add(attributes(rule));source.add(attributes(om));source.add(setters);
            }
            Map<String,Object> field=new LinkedHashMap<>();
            field.put("key",key);field.put("label",gm.hasAttribute("label")?required(gm,"label"):required(group,"text"));
            field.put("control",multi?"checkbox":"radio");field.put("options",options);field.put("order",fields.size());
            if(multi)field.put("defaultValue",defaultIndex<0?List.of():List.of(ids.get(defaultIndex)));
            else field.put("defaultValue",ids.get(defaultIndex));
            fields.add(field);
            if(assignments.putIfAbsent(key,Collections.unmodifiableMap(settersById))!=null)throw invalid("duplicate field "+key);
            source.add(attributes(group));source.add(attributes(gm));
        }
        String sourceHash=hash(json.writeValueAsBytes(source));
        Map<String,Object> catalog=new LinkedHashMap<>();
        catalog.put("gameId",id);catalog.put("gameCode",code);catalog.put("displayName",required(mapping,"displayName"));
        catalog.put("categoryCode",required(mapping,"category"));catalog.put("familyCode",required(mapping,"family"));
        catalog.put("playVersion",play);catalog.put("classificationRegionCode",required(mapping,"regionCode"));
        catalog.put("classificationName",required(mapping,"regionName"));catalog.put("regionType",required(mapping,"regionType"));
        Map<String,Object> schema=new LinkedHashMap<>();
        schema.put("gameId",id);schema.put("gameCode",code);schema.put("playVersion",play);schema.put("sourceHash",sourceHash);schema.put("fields",fields);
        Map<String,Object> ui=new LinkedHashMap<>();ui.put("fields",fields);ui.put("roomRuleSourceHash",sourceHash);
        ui.put("bundle",required(mapping,"bundle"));ui.put("scene",required(mapping,"scene"));ui.put("configurationSource","NEWSERVER_XML");
        for(String name:List.of("smallSettleTemplate","bigSettleTemplate"))if(mapping.hasAttribute(name))ui.put(name,required(mapping,name));
        Map<String,Object> configuration=new LinkedHashMap<>(catalog);
        configuration.put("releaseId",positiveLong(mapping,"releaseId"));configuration.put("indexGeneration",positiveLong(mapping,"indexGeneration"));
        configuration.put("rules",schema);configuration.put("ui",ui);
        configuration.put("components",json.readValue(required(mapping,"componentsJson"),Object.class));
        if(!(configuration.get("components") instanceof Collection<?>))throw invalid("componentsJson must be an array");
        configuration.put("bundleHash",required(mapping,"bundleHash"));configuration.put("cacheEpoch",configuration.get("indexGeneration"));
        if(!String.valueOf(configuration.get("bundleHash")).matches("[0-9a-f]{64}"))throw invalid("bundleHash must be a SHA-256");
        for(String name:List.of("snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))configuration.put(name,required(mapping,name));
        configuration.put("sourceHash",sourceHash);
        catalog.put("releaseId",configuration.get("releaseId"));catalog.put("indexGeneration",configuration.get("indexGeneration"));
        catalog.put("configurationSource","NEWSERVER_XML");
        return new Game(freeze(catalog),freeze(configuration),Collections.unmodifiableMap(assignments),required(mapping,"endpoint"),required(mapping,"compatibilityFloor"),sourceHash);
    }

    /** Enhanced NewServer tables retain old attributes and expose current public field names. */
    private Game loadNative(Element mapping,Element old,Map<Integer,Element> groups,Map<Integer,Element> rules,
            SharedOpeningRuleBook sharedOpening,Map<String,String> carryPolicy)throws Exception {
        long id=positiveLong(mapping,"gameId");String code=required(mapping,"gameCode"),play=required(mapping,"playVersion");
        List<Map<String,Object>> fields=new ArrayList<>();List<Map<String,Object>> unavailable=new ArrayList<>();
        List<Object> source=new ArrayList<>();
        Map<String,String> contentAttributes=new TreeMap<>(attributes(old));
        for(String key:List.of("releaseId","indexGeneration","bundleHash","endpoint"))contentAttributes.remove(key);
        source.add(contentAttributes);
        Map<String,Object> runtimeDefaults=new LinkedHashMap<>();
        for(Element value:children(mapping,"default")){
            String key=required(value,"key");Object parsed;
            if(value.hasAttribute("ruleId")){
                Element definition=rules.get(integer(value,"ruleId"));if(definition==null)throw invalid("missing default rule");
                if(!required(value,"expectedArray").equals(definition.getAttribute("array")))throw invalid("default rule requires review");
                source.add(attributes(definition));
                parsed=Arrays.stream(required(definition,"array").split("\\|")).map(Integer::parseInt).toList();
            }else parsed=json.readValue(required(value,"json"),Object.class);
            if(parsed==null||runtimeDefaults.putIfAbsent(key,parsed)!=null)throw invalid("invalid runtime default "+key);
            source.add(attributes(value));
        }
        Set<String> keys=new HashSet<>();
        boolean cx=CxXmlRules.matches(id,code,play);
        if(cx){
            fields.addAll(CxXmlRules.fields(groups,rules,runtimeDefaults));
            fields.forEach(f->keys.add(f.get("key").toString()));
            source.add(carryPolicy);
            source.add(fields.stream().toList());
            source.add(runtimeDefaults);
        }
        for(Element group:groups.values()) {
            source.add(attributes(group));
            for(String ref:required(group,"rule").split("\\|")) {
                Element rule=rules.get(Integer.parseInt(ref));if(rule==null)throw invalid("missing rule "+ref);
                source.add(attributes(rule));
            }
            if(cx)continue;
            List<Element> bindings=children(group,"field");
            if(bindings.isEmpty()) {
                if(!group.getAttribute("support").equals("UNAVAILABLE"))throw invalid("unclassified group "+group.getAttribute("key"));
                unavailable.add(Map.of("legacyGroupId",integer(group,"key"),"label",required(group,"text"),"reason",required(group,"reason")));
                fields.add(Map.of("key","unavailableGroup"+group.getAttribute("key"),"label",required(group,"text")+"（暂未开放）",
                        "control","radio","disabled",true,"options",List.of(),"order",fields.size(),"helpText",required(group,"reason")));
                continue;
            }
            for(Element field:bindings) {
                String key=required(field,"key");if(!keys.add(key))throw invalid("duplicate native field "+key);
                List<Map<String,Object>> options=new ArrayList<>();List<Object> defaultCandidates=new ArrayList<>();
                for(Element option:children(field,"option")) {
                    int ruleId=integer(option,"ruleId");Element rule=rules.get(ruleId);
                    if(rule==null||!Arrays.asList(group.getAttribute("rule").split("\\|")).contains(String.valueOf(ruleId)))throw invalid("option outside group "+ruleId);
                    if(!required(option,"expectedType").equals(rule.getAttribute("type"))
                            ||!required(option,"expectedArray").equals(rule.getAttribute("array")))throw invalid("native binding requires review after legacy rule change "+ruleId);
                    Object value;
                    if(option.hasAttribute("arrayIndex")) {
                        String[] array=required(rule,"array").split("\\|");int index=integer(option,"arrayIndex");
                        if(index<0||index>=array.length)throw invalid("invalid native array index");value=Integer.parseInt(array[index]);
                    }else value=json.readValue(required(option,"valueJson"),Object.class);
                    if(value==null||options.stream().anyMatch(o->Objects.equals(o.get("value"),value)))throw invalid("null or duplicate native option value");
                    options.add(Map.of("value",value,"label",required(option,"label")));
                    if(option.hasAttribute("default")&&bool(option,"default"))defaultCandidates.add(value);
                    source.add(attributes(option));
                }
                String control=required(field,"control");boolean multi=control.equals("checkbox");
                if(!multi&&!control.equals("radio"))throw invalid("unsupported native control");
                if(options.isEmpty()||!multi&&defaultCandidates.size()!=1)throw invalid("native field needs options and an explicit default "+key);
                Map<String,Object> projected=new LinkedHashMap<>();projected.put("key",key);projected.put("label",required(field,"label"));
                projected.put("control",control);projected.put("order",fields.size());projected.put("options",options);
                projected.put("defaultValue",multi?defaultCandidates:defaultCandidates.getFirst());fields.add(projected);source.add(attributes(field));
            }
        }
        var openingFields=sharedOpening.nativeFields(mapping,keys,unavailable,fields.size());
        if(!openingFields.isEmpty()){fields.addAll(openingFields);source.add(openingFields);}
        // Publishing metadata is excluded from content hashing so a release can bind this exact digest.
        String sourceHash=hash(cx?json.writer(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(source):json.writeValueAsBytes(source));
        Map<String,Object> catalog=new LinkedHashMap<>();catalog.put("gameId",id);catalog.put("gameCode",code);
        for(String key:List.of("displayName","categoryCode","familyCode","classificationRegionCode","classificationName","regionType","regionScope","sourceModule"))catalog.put(key,required(mapping,key));
        catalog.put("playVersion",play);catalog.put("configurationSource","NEWSERVER_XML");
        long release=positiveLong(mapping,"releaseId"),generation=positiveLong(mapping,"indexGeneration");
        catalog.put("releaseId",release);catalog.put("indexGeneration",generation);
        Map<String,Object> schema=new LinkedHashMap<>();schema.put("gameId",id);schema.put("gameCode",code);schema.put("playVersion",play);schema.put("sourceHash",sourceHash);schema.put("fields",fields);schema.put("roomMeasureKind",required(mapping,"roomMeasureKind"));
        Map<String,Object> ui=new LinkedHashMap<>();ui.put("fields",fields);ui.put("roomRuleSourceHash",sourceHash);ui.put("configurationSource","NEWSERVER_XML");ui.put("unavailableRules",unavailable);
        for(String key:List.of("bundle","scene","smallSettleTemplate","bigSettleTemplate"))ui.put(key,required(mapping,key));
        Map<String,Object> config=new LinkedHashMap<>(catalog);config.put("rules",schema);config.put("ui",ui);config.put("sourceHash",sourceHash);config.put("runtimeDefaults",runtimeDefaults);
        if(cx){config.put("carryPolicy",carryPolicy);ui.put("carryPolicy",carryPolicy);}
        config.put("components",json.readValue(required(mapping,"componentsJson"),Object.class));
        if(!(config.get("components") instanceof List<?>))throw invalid("componentsJson must be an array");
        String bundleHash=required(mapping,"bundleHash");if(!bundleHash.matches("[0-9a-f]{64}"))throw invalid("bundleHash must be SHA-256");
        config.put("bundleHash",bundleHash);config.put("cacheEpoch",generation);
        for(String key:List.of("snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))config.put(key,required(mapping,key));
        return new Game(freeze(catalog),freeze(config),Map.of(),required(mapping,"endpoint"),required(mapping,"compatibilityFloor"),sourceHash);
    }

    @SuppressWarnings("unchecked") private Map<String,Object> freeze(Map<String,Object> value)throws Exception {
        return (Map<String,Object>)immutable(json.readValue(json.writeValueAsBytes(value),new TypeReference<Map<String,Object>>(){}));
    }
    private static Object immutable(Object value) {
        if(value instanceof Map<?,?> map) { Map<String,Object> out=new TreeMap<>();map.forEach((k,v)->out.put(String.valueOf(k),immutable(v)));return Collections.unmodifiableMap(out); }
        if(value instanceof List<?> list)return list.stream().map(XmlGameConfigurationRepository::immutable).toList();
        return value;
    }
    private static Element read(Path path)throws Exception {
        var factory=DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities",false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        factory.setXIncludeAware(false);factory.setExpandEntityReferences(false);
        try(var input=Files.newInputStream(path)){return factory.newDocumentBuilder().parse(input).getDocumentElement();}
    }
    private static Map<Integer,Element> index(Element root,String description) {
        Map<Integer,Element> out=new LinkedHashMap<>();
        for(Element row:children(root,"sample"))if(out.putIfAbsent(integer(row,"key"),row)!=null)throw invalid("duplicate "+description);
        // NewServer contains duplicate sid values. Its game lookup uses key, not sid.
        return out;
    }
    private static List<Element> children(Element parent,String name) {
        List<Element> out=new ArrayList<>();
        for(var node=parent.getFirstChild();node!=null;node=node.getNextSibling())if(node instanceof Element e&&e.getTagName().equals(name))out.add(e);
        return out;
    }
    private static Map<String,String> attributes(Element element) {
        Map<String,String> result=new TreeMap<>();var attrs=element.getAttributes();
        for(int i=0;i<attrs.getLength();i++)result.put(attrs.item(i).getNodeName(),attrs.item(i).getNodeValue());return result;
    }
    private static String required(Element e,String key) { String value=e.getAttribute(key).trim();if(value.isEmpty())throw invalid("missing "+key+" on "+e.getTagName());return value; }
    private static int integer(Element e,String key) { return Integer.parseInt(required(e,key)); }
    private static long positiveLong(Element e,String key) { long value=Long.parseLong(required(e,key));if(value<=0)throw invalid(key+" must be positive");return value; }
    private static boolean bool(Element e,String key) { return switch(required(e,key)){case "true","1"->true;case "false","0"->false;default->throw invalid("invalid boolean "+key);}; }
    private static String hash(byte[] value)throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
    private static boolean compatible(String client,String floor) {
        if(client==null||!client.matches("\\d+\\.\\d+\\.\\d+")||!floor.matches("\\d+\\.\\d+\\.\\d+"))throw invalid("semantic client version required");
        String[] a=client.split("\\."),b=floor.split("\\.");
        for(int i=0;i<3;i++){int result=new java.math.BigInteger(a[i]).compareTo(new java.math.BigInteger(b[i]));if(result!=0)return result>0;}return true;
    }
    private static HallError invalid(String message) { return new HallError(503,"HALL_XML_CONFIGURATION_INVALID",message); }
}
