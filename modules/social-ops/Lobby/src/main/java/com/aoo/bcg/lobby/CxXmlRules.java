package com.aoo.bcg.lobby;

import java.util.*;
import org.w3c.dom.Element;

/** Binding for the original 2999 groups. The catalog still owns activation and release identity. */
final class CxXmlRules {
    private CxXmlRules() {}
    static boolean matches(long id, Object code, Object version) {
        return id==2999 && "chengdu2999".equals(code) && "cx-v1.0.0".equals(version);
    }

    static List<Map<String,Object>> fields(Map<Integer,Element> groups,Map<Integer,Element> definitions,
                                          Map<String,Object> defaults) {
        var out=new ArrayList<Map<String,Object>>();
        var choices=new ArrayList<Map<String,Object>>();
        rounds(choices,groups,definitions,1,"ROOM_ROUNDS","全桌");
        for(int id:ids(groups,3)){
            var minutes=array(definitions,id);
            if(minutes.length!=2||minutes[0]!=1||!Set.of(30,45,60).contains(minutes[1]))
                throw new IllegalArgumentException("unsupported CX personal timer");
            choices.add(option("PLAYER_TIME:"+minutes[1],"个人"+minutes[1]+"分钟"));
        }
        rounds(choices,groups,definitions,26,"PLAYER_ROUNDS","个人");
        out.add(field("cxCycle","结算方式",choices,Integer.parseInt(groups.get(29990001).getAttribute("defaultIndex")),0));
        for(int group:List.of(2,4,5,6,24)){
            String key=switch(group){
                case 2 -> "startPlayers"; case 4 -> "operationSeconds"; case 5 -> "standPolicy";
                case 6 -> "mangoRaise"; default -> "mangoFlipMode";
            };
            var options=new ArrayList<Map<String,Object>>();
            int selected=Integer.parseInt(groups.get(29990000+group).getAttribute("defaultIndex"));
            int index=0;
            int filtered=0;
            for(int id:ids(groups,group)){
                var values=array(definitions,id);
                if(group==2 && values[0]!=8){index++;continue;}
                Object value=switch(group){
                    case 2 -> values[3];
                    case 5 -> List.of("EVERYONE","LOSER_ONLY","NOBODY").get(values[0]);
                    case 24 -> List.of("LADDER","ROLLING").get(values[0]-1);
                    default -> values[0];
                };
                if(index++==selected)filtered=options.size();
                options.add(option(value,definitions.get(id).getAttribute("memo")));
            }
            String label=switch(group){
                case 2 -> "开局人数"; case 4 -> "操作时间"; case 5 -> "站起规则";
                case 6 -> "升芒"; default -> "芒果翻法";
            };
            out.add(field(key,label,options,filtered,out.size()));
        }
        var flags=List.of("earthNineKing","everyHandMango","fireproofCard","restMango",
                "beatMango","firstRoundCanRest","eachPlayerMustFollow","bigHeadKeepsBase");
        var features=new ArrayList<Map<String,Object>>();
        int[] featureIds=ids(groups,7);
        Set<Integer> checked=featureDefaults(groups.get(29990007),featureIds);
        var defaultsForFeatures=new ArrayList<String>();
        for(int id:featureIds){
            Element def=definitions.get(id);
            int index=Integer.parseInt(def.getAttribute("type"))/100-13;
            String feature=flags.get(index);
            features.add(option(feature,def.getAttribute("memo")));
            if(checked.contains(id))defaultsForFeatures.add(feature);
        }
        out.add(Map.of("key","cxFeatures","label","玩法","control","checkbox","options",features,
                "defaultValue",List.copyOf(defaultsForFeatures),"order",out.size()));
        for(int group:List.of(27,28)){
            int id=ids(groups,group)[0];
            var bounds=array(definitions,id);
            if(bounds.length!=3 || bounds[1]<0 || bounds[0]<bounds[1] || bounds[0]>bounds[2])
                throw new IllegalArgumentException("invalid CX score bounds");
            out.add(Map.of("key",group==27?"mangoScore":"openingBet","label",definitions.get(id).getAttribute("memo"),
                    "control","number","defaultValue",bounds[0],"min",bounds[1],"max",bounds[2],"order",out.size()));
        }
        int capacity=selected(groups,definitions,2);
        if(capacity!=8||selected(groups,definitions,14)!=1||selected(groups,definitions,19)!=1)
            throw new IllegalArgumentException("CX requires eight seats, spectator entry and automatic readiness");
        defaults.put("maxPlayers",capacity);
        defaults.put("spectatorEntry",true);
        defaults.put("autoReady",true);
        defaults.put("seatRetentionSeconds",selected(groups,definitions,15));
        defaults.put("seatConfirmationSeconds",selected(groups,definitions,18));
        defaults.put("supplementNextRound",selected(groups,definitions,23)==1);
        defaults.put("autoOperateAfterTimeouts",selected(groups,definitions,25));
        int[] split=selectedValues(groups,definitions,17);
        if(split.length!=4 || split[1]<0) throw new IllegalArgumentException("invalid CX split extension");
        defaults.put("splitExtensionRoomCards",split[1]);
        defaults.put("splitSeconds",split[0]);
        defaults.put("splitExtensionSeconds",split[2]);
        defaults.put("splitExtensionLimit",split[3]);
        return out;
    }

    private static void rounds(List<Map<String,Object>> choices,Map<Integer,Element> groups,
                               Map<Integer,Element> rules,int group,String mode,String label){
        var seen=new HashSet<Integer>();
        for(int id:ids(groups,group)){
            int[] value=array(rules,id);
            if(value.length!=1||!Set.of(10,20,30).contains(value[0])||!seen.add(value[0]))
                throw new IllegalArgumentException("unsupported or duplicate CX hand count");
            choices.add(option(mode+":"+value[0],label+value[0]+"局"));
        }
    }

    private static Set<Integer> featureDefaults(Element group,int[] ids){
        int index=Integer.parseInt(group.getAttribute("defaultIndex"));
        if(index < -1 || index>=ids.length)throw new IllegalArgumentException("invalid CX feature default index");
        if(!group.hasAttribute("openDefaultRuleIds"))return index<0?Set.of():Set.of(ids[index]);
        if(index!=-1)throw new IllegalArgumentException("conflicting CX feature defaults");
        Set<Integer> checked=new HashSet<>();
        for(String value:group.getAttribute("openDefaultRuleIds").split("[|]",-1)){
            int id=Integer.parseInt(value);
            if(Arrays.stream(ids).noneMatch(option->option==id) || !checked.add(id))
                throw new IllegalArgumentException("unknown or repeated CX feature default "+id);
        }
        return checked;
    }

    static void normalize(Map<String,Object> selected) {
        String[] parts=String.valueOf(selected.remove("cxCycle")).split(":");
        selected.put("settlementMode",parts[0]);
        String limit=switch(parts[0]){
            case "ROOM_ROUNDS" -> "roomRoundCount";
            case "PLAYER_ROUNDS" -> "playerRoundCount";
            case "PLAYER_TIME" -> "playerDurationMinutes";
            default -> throw new IllegalArgumentException("unsupported CX cycle");
        };
        selected.put(limit,Integer.parseInt(parts[1]));
        var enabled=(Collection<?>)selected.remove("cxFeatures");
        for(String flag:List.of("earthNineKing","everyHandMango","fireproofCard","restMango",
                "beatMango","firstRoundCanRest","eachPlayerMustFollow","bigHeadKeepsBase"))
            selected.put(flag,enabled!=null&&enabled.contains(flag));
        if(((Number)selected.get("openingBet")).intValue()<((Number)selected.get("mangoScore")).intValue())
            throw com.aoo.bcg.hall.http.HallError.bad("HALL_RULE_VALUE_INVALID","发招分数不能低于芒果分数");
    }

    private static Map<String,Object> field(String key,String label,List<Map<String,Object>> options,int index,int order){
        return Map.of("key",key,"label",label,"control","radio","defaultValue",options.get(index).get("value"),
                "options",options,"order",order,"visible",true);
    }
    private static Map<String,Object> option(Object value,String label){return Map.of("value",value,"label",label);}
    private static int[] ids(Map<Integer,Element> groups,int group){
        return numbers(groups.get(29990000+group).getAttribute("rule"));
    }
    private static int selected(Map<Integer,Element> groups,Map<Integer,Element> definitions,int group){
        return selectedValues(groups,definitions,group)[0];
    }
    private static int[] selectedValues(Map<Integer,Element> groups,Map<Integer,Element> definitions,int group){
        int[] options=ids(groups,group);
        int index=Integer.parseInt(groups.get(29990000+group).getAttribute("defaultIndex"));
        if(index<0 || index>=options.length) throw new IllegalArgumentException("invalid CX default index "+group);
        return array(definitions,options[index]);
    }
    private static int[] array(Map<Integer,Element> definitions,int id){
        return numbers(definitions.get(id).getAttribute("array"));
    }
    private static int[] numbers(String raw){return Arrays.stream(raw.split("[|]")).mapToInt(Integer::parseInt).toArray();}
}
