package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.hall.http.HallError;
import org.w3c.dom.Element;
import java.util.*;

/** Projects the single 5000 source into current XML forms; historical wire IDs are aliases, not authored rules. */
final class SharedOpeningRuleBook {
    private final List<Element> groups;
    private final SharedOpeningRestrictions restrictions;
    private final Map<Integer,Element> definitions;
    private final Set<Integer> canonicalMovedIds = new HashSet<>();

    SharedOpeningRuleBook(Element shared,Map<Integer,Element> definitions){
        this.definitions=definitions;
        groups=shared==null?List.of():children(shared,"commonGroup");
        restrictions=new SharedOpeningRestrictions(groups,shared==null?Map.of():definitions);
        if(shared==null)return;
        for(var source:children(shared,"sample")){
            if("1".equals(source.getAttribute("workbookOnly"))){
                if(number(source,"key")/10000!=5000)throw invalid("workbook rule is not in 5000");
                canonicalMovedIds.add(number(source,"key"));
            }
            if(!source.hasAttribute("legacyRuleIds"))continue;
            if(number(source,"key")/10000!=5000)throw invalid("opening rule is not in 5000");
            canonicalMovedIds.add(number(source,"key"));
            for(int id:ids(source,"legacyRuleIds")){
                var alias=(Element)source.cloneNode(false);
                alias.setAttribute("sid",Integer.toString(id));
                alias.setAttribute("key",Integer.toString(id));
                if(source.hasAttribute("legacyMemo"))alias.setAttribute("memo",source.getAttribute("legacyMemo"));
                var previous=definitions.putIfAbsent(id,alias);
                if(previous!=null&&!List.of("type","runtimeType","array","memo").stream().allMatch(key->
                        previous.getAttribute(key).equals(alias.getAttribute(key))))
                    throw invalid("incompatible historic opening rule "+id);
            }
        }
        Set<Integer> keys=new HashSet<>();
        for(var group:groups){
            int key=number(group,"key");
            if(key/10000!=5000||!keys.add(key)||ids(group,"rule").stream().anyMatch(id->id/10000!=5000||!definitions.containsKey(id)))
                throw invalid("invalid shared opening group "+key);
            Set<Integer> games=new HashSet<>();
            for(var compat:children(group,"compat")){
                if(!games.add(number(compat,"gameId"))||ids(compat,"rule").stream().anyMatch(id->!definitions.containsKey(id)))
                    throw invalid("invalid historical opening group "+key);
            }
        }
    }

    boolean isNewDefinitionForLegacyPlay(int id,Map<Integer,Element> projectedGroups){
        return canonicalMovedIds.contains(id)&&projectedGroups.values().stream().noneMatch(g->ids(g,"rule").contains(id));
    }

    Map<Integer,Element> indexedGroups(Element game,Map<Integer,Element> regionGroups){
        return indexedGroups(game,regionGroups,false);
    }

    Map<Integer,Element> indexedGroups(Element game,Map<Integer,Element> regionGroups,boolean trusteeOnly){
        if(groups.isEmpty())return regionGroups;
        var merged=new TreeMap<>(regionGroups);
        Map<Integer,Integer> projectedKeys=new HashMap<>(), afterByKey=new LinkedHashMap<>();
        for(var shared:groups){
            // PDK already owns specific payment and governance fields. Import only
            // the explicitly migrated trustee row; do not add a second cluster.
            if("roomRestriction".equals(shared.getAttribute("nativeKey")))continue; // Projected once by SharedOpeningRestrictions.
            if("roomSettlementPresentation".equals(shared.getAttribute("capability")) && compat(shared,game)==null)continue;
            if(trusteeOnly && (number(shared,"key")!=50000079 || compat(shared,game)==null))continue;
            Element compat=compat(shared,game);
            Element row=(Element)shared.cloneNode(false);
            if(compat!=null)for(String key:List.of("key","rule","text","defaultIndex","openOptInRuleId"))
                if(compat.hasAttribute(key))row.setAttribute(key,compat.getAttribute(key));
            if(!available(shared,game))row.setAttribute("show","0");
            int key=number(row,"key");
            row.setAttribute("sid",Integer.toString(key));
            projectedKeys.put(number(shared,"key"),key);
            if(shared.hasAttribute("afterGroup"))afterByKey.put(key,number(shared,"afterGroup"));
            var previous=merged.put(key,row);
            if(previous!=null&&!previous.getAttribute("rule").equals(row.getAttribute("rule")))
                throw invalid("incompatible duplicate opening group "+key);
        }
        if(afterByKey.isEmpty())return merged;
        Map<Integer,Element> ordered=new LinkedHashMap<>();
        for(var row:merged.entrySet()){
            if(afterByKey.containsKey(row.getKey()))continue;
            ordered.put(row.getKey(),row.getValue());
            afterByKey.forEach((key,anchor)->{
                if(Objects.equals(row.getKey(),projectedKeys.get(anchor)))ordered.put(key,merged.get(key));
            });
        }
        if(ordered.size()!=merged.size())throw invalid("missing shared opening group anchor");
        return ordered;
    }

    String unavailableReason(int id,Element game){
        Element rule=definitions.get(id);
        if(rule==null||!rule.hasAttribute("openingCapability"))return "";
        String key=required(rule,"openingCapability");
        boolean enabled=game.hasAttribute(key) ? Boolean.parseBoolean(game.getAttribute(key))
                : rule.hasAttribute("supportedGameIds") && ids(rule,"supportedGameIds").contains(openingBookId(game));
        return enabled?"":required(rule,"unavailableReason");
    }

    List<Map<String,Object>> nativeFields(Element game,Set<String> existing,List<Map<String,Object>> unavailable,int firstOrder){
        List<Map<String,Object>> fields=new ArrayList<>();
        for(var group:groups){
            if("roomRestriction".equals(group.getAttribute("nativeKey")))continue;
            if("roomSettlementPresentation".equals(group.getAttribute("capability")))continue;
            String key=required(group,"nativeKey");
            if(!existing.add(key)||key.equals("paymentMode")&&existing.contains("payerMode"))continue;
            if(!available(group,game)){
                unavailable.add(Map.of("legacyGroupId",number(group,"key"),"label",required(group,"text"),
                        "reason",group.hasAttribute("unavailableReason") ? required(group,"unavailableReason") : "玩法尚未注册权威超时托管"));
                continue;
            }
            var ids=ids(group,"rule");
            int index=number(group,"defaultIndex");
            List<Map<String,Object>> options=new ArrayList<>();
            Object defaultValue;
            boolean multi=group.getAttribute("isCheckBox").equals("0")&&!group.hasAttribute("nativeOff");
            if(group.hasAttribute("nativeOff")){
                int off=number(group,"nativeOff");
                if(ids.size()!=1||index!=-1)throw invalid("invalid shared opt-in choices");
                var rule=definitions.get(ids.getFirst());
                options.add(Map.of("value",number(rule,"array"),"label","托管"));
                options.add(Map.of("value",off,"label","不托管"));
                defaultValue=off;
            }else{
                for(int id:ids){
                    var rule=definitions.get(id);
                    String reason=unavailableReason(id,game), label=required(rule,"memo");
                    if(reason.isEmpty())options.add(Map.of("value",required(rule,"nativeValue"),"label",label));
                    else options.add(Map.of("value",required(rule,"nativeValue"),"label",label+"（"+reason+"）","helpText",reason,"disabled",true));
                }
                if(multi&&index==-1)defaultValue=List.of();
                else {
                    if(index<0||index>=options.size()||Boolean.TRUE.equals(options.get(index).get("disabled")))
                        throw invalid("invalid shared native default");
                    var value=options.get(index).get("value");
                    defaultValue=multi?List.of(value):value;
                }
            }
            Map<String,Object> field=new LinkedHashMap<>(Map.of("key",key,"label",required(group,"text"),
                    "control",multi?"checkbox":"radio","options",options,"order",firstOrder+fields.size()));
            if(options.stream().allMatch(option->Boolean.TRUE.equals(option.get("disabled"))))field.put("disabled",true);
            else field.put("defaultValue",defaultValue);
            fields.add(field);
        }
        return fields;
    }

    SharedOpeningRestrictions restrictions(){return restrictions;}

    /** Regional definitions remain immutable. The common overlay is validated independently. */
    Map<String,Object> openingUi(long gameId,Object code,Object play,Map<String,Object> ui,boolean xmlPublished){
        var base = openingUi(openingBookId(gameId,code,play),ui,xmlPublished,true);
        var opening = restrictions.project(gameId,code,play,base,xmlPublished);
        return LobbyPdkPassDefaults.projectUi(opening, gameId, String.valueOf(play));
    }

    /** Legacy XML projection only. Published menus use the full identity overload above. */
    Map<String,Object> openingUi(long gameId,Map<String,Object> ui,boolean xmlPublished){
        return openingUi(gameId,ui,xmlPublished,false);
    }

    private Map<String,Object> openingUi(long gameId,Map<String,Object> ui,boolean xmlPublished,boolean withRegionalRestrictions){
        // Published common checkboxes automatically sit below region fields.
        // The XML opt-in for timeout is rendered as radio; payment remains unchanged.
        var tail=groups.stream().filter(g->!withRegionalRestrictions || !"50000083".equals(g.getAttribute("key")))
                .filter(g->"1".equals(g.getAttribute("show"))
                &&"0".equals(g.getAttribute("isCheckBox"))&&!g.hasAttribute("nativeOff")
                &&!g.hasAttribute("openOptInRuleId")).toList();
        if(tail.isEmpty()||!(ui.get("fields") instanceof List<?> raw)||raw.isEmpty())return ui;
        List<Object> fields=new ArrayList<>(raw);
        long order=raw.stream().filter(Map.class::isInstance).map(Map.class::cast).map(f->f.get("order"))
                .filter(Number.class::isInstance).mapToLong(n->((Number)n).longValue()).max().orElse(0);
        List<Map<String,Object>> bottom=new ArrayList<>();
        for(var group:tail){
            int id=number(group,"key");
            var compat=compat(group,Long.toString(gameId));
            int projectedId=compat==null||!compat.hasAttribute("key")?id:number(compat,"key");
            List<Integer> ruleIds=compat!=null&&compat.hasAttribute("rule")?ids(compat,"rule"):ids(group,"rule");
            String label=group.hasAttribute("openTitle")?required(group,"openTitle"):required(group,"text");
            String key=required(group,"nativeKey");
            Map<String,Object> row=null;
            List<?> signedOptions=List.of();
            String optionId="ruleId";
            for(var iterator=fields.iterator();iterator.hasNext();){
                var field=iterator.next();
                if(!(field instanceof Map<?,?> published)||Boolean.FALSE.equals(published.get("visible"))
                        ||!(published.get("options") instanceof List<?> options))continue;
                boolean signedLegacy=xmlPublished&&Objects.equals(published.get("key"),"xmlGroup_"+projectedId)
                        &&Objects.equals(published.get("xmlGroupId"),projectedId);
                boolean signedNative=Objects.equals(published.get("key"),key)
                        &&(Objects.equals(published.get("openingSharedGroupId"),id)
                        ||xmlPublished&&hasOnlySharedNativeOptions(options,ruleIds));
                if(!signedLegacy&&!signedNative)continue;
                row=new LinkedHashMap<>();
                for(var entry:published.entrySet())row.put(String.valueOf(entry.getKey()),entry.getValue());
                signedOptions=options;
                optionId=signedLegacy?"ruleId":"value";
                iterator.remove();
                break;
            }
            boolean matched=row!=null;
            if(!matched)row=new LinkedHashMap<>(Map.of("key","openingShared_"+id,"control","checkbox","disabled",true));
            List<Object> options=new ArrayList<>();
            Set<Object> previous=new HashSet<>(signedOptions);
            for(int ruleId:ruleIds){
                Element definition=definitions.get(ruleId);
                Object identity=optionId.equals("ruleId")?ruleId:required(definition,"nativeValue");
                var signed=lookupOption(signedOptions,optionId,identity);
                if(signed!=null){options.add(signed);previous.remove(signed);continue;}
                String reason=definition.hasAttribute("unavailableReason")?required(definition,"unavailableReason")
                        :"玩法未接通";
                options.add(Map.of("value",ruleId,"label",required(definition,"memo")+"（"+reason+"）",
                        "helpText",reason,"disabled",true));
            }
            // Old signed indices stay compatible even when a source entry is retired.
            if(matched)for(Object option:signedOptions)if(previous.contains(option))options.add(option);
            row.put("label",label);
            row.put("options",List.copyOf(options));
            row.put("order",++order);
            bottom.add(Collections.unmodifiableMap(row));
        }
        fields.addAll(bottom);
        var result=new LinkedHashMap<>(ui);result.put("fields",List.copyOf(fields));
        return Collections.unmodifiableMap(result);
    }

    private boolean hasOnlySharedNativeOptions(List<?> options,List<Integer> ids){
        if(options.isEmpty())return false;
        return options.stream().allMatch(option->option instanceof Map<?,?> row
                &&ids.stream().map(definitions::get).anyMatch(rule->
                    rule.hasAttribute("nativeValue")&&Objects.equals(row.get("value"),rule.getAttribute("nativeValue"))));
    }

    private static Map<?,?> lookupOption(List<?> options,String key,Object value){
        for(var option:options)if(option instanceof Map<?,?> row&&Objects.equals(row.get(key),value))return row;
        return null;
    }

    private static boolean available(Element group,Element game){
        return !group.hasAttribute("capability")||compat(group,game)!=null
                ||Boolean.parseBoolean(game.getAttribute(required(group,"capability")));
    }
    private static Element compat(Element group,Element game){
        return compat(group,Integer.toString(openingBookId(game)));
    }
    private static int openingBookId(Element game) {
        String code=game.hasAttribute("gameCode")?game.getAttribute("gameCode"):game.getAttribute("code");
        return openingBookId(number(game,"gameId"),code,game.getAttribute("playVersion"));
    }

    private static int openingBookId(long gameId,Object code,Object play) {
        // An authored opening schema key, not a runtime id or admission alias.
        if (MahjongIdentity.find(gameId,code,play).isPresent())
            return 1001; // Immutable schema key of the authored XML.
        if (com.aoo.bcg.gamespi.ChengduPdkIdentity.find(gameId,code,play).isPresent()) return 2001;
        return gameId==1001?0:Math.toIntExact(gameId);
    }

    private static Element compat(Element group,String gameId){
        return children(group,"compat").stream().filter(row->row.getAttribute("gameId").equals(gameId))
                .findFirst().orElse(null);
    }
    private static List<Integer> ids(Element e,String attr){
        return Arrays.stream(required(e,attr).split("\\|")).map(Integer::parseInt).toList();
    }
    private static int number(Element e,String attr){return Integer.parseInt(required(e,attr));}
    private static String required(Element e,String attr){
        String value=e.getAttribute(attr).trim();
        if(value.isEmpty())throw invalid("shared opening rule missing "+attr);
        return value;
    }
    private static List<Element> children(Element e,String name){
        List<Element> out=new ArrayList<>();
        for(var node=e.getFirstChild();node!=null;node=node.getNextSibling())
            if(node instanceof Element child&&child.getTagName().equals(name))out.add(child);
        return out;
    }
    private static HallError invalid(String message){return new HallError(503,"HALL_XML_CONFIGURATION_INVALID",message);}
}
