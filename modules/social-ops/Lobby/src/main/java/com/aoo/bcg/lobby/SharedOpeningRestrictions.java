package com.aoo.bcg.lobby;
import com.aoo.bcg.common.concurrency.RoomTrusteeClock;


import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import java.util.*;
import org.w3c.dom.Element;

/** The common overlay never modifies a regional validator or its published option indices. */
final class SharedOpeningRestrictions {
    private static final int GROUP = 50000083;
    private static final String COMMON = "openingShared_" + GROUP;
    private static final int GPS=50008301, IP=50008401, CHAT=50008501, DISTANCE=50008601, ITEMS=50008701;
    // The first signed 5000 book had five samples and no commonGroup/nativeValue.
    private static final Map<Integer,String> ORIGINAL = Map.of(GPS,"gps_limit", IP,"ip_limit",
            CHAT,"chat_muted", DISTANCE,"distance_warning", ITEMS,"interaction_forbidden");
    // Presentation is orthogonal to regional scores and signed option indexes.
    private final List<Map<String,Object>> presentations = new ArrayList<>();
    private final Set<String> hiddenPresentation = new HashSet<>();
    private final Set<String> popupKeys = new HashSet<>();
    private final Map<Integer,String> presentationLabels=new HashMap<>();
    private String presentationTitle;
    private String presentationDefault;
    private static final String PRESENTATION="settlementPresentation";

    private static final String TOGGLE="openingTimeoutTrustee";
    private static final String LOCK="_timeoutTrusteeV1";
    private static final String CLOCK=RoomTrusteeClock.SECONDS;
    private static final int DEFAULT_SECONDS=15;
    private static final Set<String> CLOCK_FIELDS=Set.of("operationTime","operationSeconds","operationTimeoutSeconds");
    private int trusteeId, trusteeThreshold;
    private boolean trusteeDefault;
    private String footerTitle="其他";
    private String trusteeTitle="", trusteeAlias="";
    private final Map<Integer,Element> rules = new LinkedHashMap<>();
    private final Map<String,Integer> nativeIds = new HashMap<>();

    SharedOpeningRestrictions(List<Element> groups, Map<Integer,Element> definitions) {
        for(Element spec:groups){
            if(!"roomSettlementPresentation".equals(spec.getAttribute("capability")) ||
                    !"1".equals(spec.getAttribute("show")))continue;
            check(presentations.isEmpty() && "1".equals(spec.getAttribute("isCheckBox"))
                    && PRESENTATION.equals(spec.getAttribute("nativeKey")));
            presentationTitle=spec.getAttribute("openTitle");
            if(presentationTitle.isBlank())presentationTitle=spec.getAttribute("text");
            hiddenPresentation.addAll(Arrays.asList(spec.getAttribute("hiddenGameIds").split("\\|")));
            popupKeys.addAll(Arrays.asList(spec.getAttribute("legacyPopupFields").split("\\|")));
            for(String ref:spec.getAttribute("rule").split("\\|")){
                Element rule=definitions.get(Integer.parseInt(ref));
                check(rule!=null && "64".equals(rule.getAttribute("runtimeType")));
                String value=rule.getAttribute("nativeValue");
                check(Set.of("POPUP","FLOATING").contains(value)
                        && presentations.stream().noneMatch(x->value.equals(x.get("value"))));
                String label=rule.getAttribute("openLabel");
                if(label.isBlank())label=rule.getAttribute("memo");
                check(!label.isBlank() && presentationLabels.putIfAbsent(Integer.parseInt(rule.getAttribute("array")),label)==null);
                presentations.add(Map.of("value",value,"label",label));
            }
            check(presentations.size()==2);
            presentationDefault=(String)presentations.get(Integer.parseInt(spec.getAttribute("defaultIndex"))).get("value");
        }
        var group=groups.stream().filter(e->String.valueOf(GROUP).equals(e.getAttribute("key"))).findFirst();
        if(group.isPresent()){
            var row=group.get();
            if(!"1".equals(row.getAttribute("show")))return;
            if(!row.getAttribute("footerTitle").isBlank())footerTitle=row.getAttribute("footerTitle");
            for(Element sibling:groups){
                if("timeoutTrustee".equals(sibling.getAttribute("capability"))
                        && "1".equals(sibling.getAttribute("show")))
                {
                    trusteeId=Integer.parseInt(sibling.getAttribute("rule"));
                    var timer=definitions.get(trusteeId);
                    check(timer!=null && "71".equals(timer.getAttribute("runtimeType")));
                    trusteeThreshold=Integer.parseInt(timer.getAttribute("array"));
                    check(trusteeThreshold>0);
                    trusteeDefault="0".equals(sibling.getAttribute("nativeDefaultIndex"));
                    trusteeTitle=sibling.getAttribute("openTitle");
                    trusteeAlias=sibling.getAttribute("legacyToggleValue");
                }
            }
            check("0".equals(row.getAttribute("isCheckBox")) && "roomRestriction".equals(row.getAttribute("nativeKey")));
            for(String value:row.getAttribute("rule").split("\\|",-1))add(Integer.parseInt(value),definitions);
        }
        // A trustee or payment group never suppresses independent shared restrictions.
        if(group.isEmpty()) ORIGINAL.keySet().stream().sorted().filter(definitions::containsKey)
                .filter(id -> !rules.containsKey(id)).forEach(id -> add(id,definitions));
    }

    private void add(int id,Map<Integer,Element> definitions){
        var element=definitions.get(id);
        check(id/10000==5000 && element!=null && !element.getAttribute("memo").isBlank()
                && rules.putIfAbsent(id,element)==null);
        String key=element.getAttribute("nativeValue").trim();
        if(key.isEmpty())key=ORIGINAL.get(id);
        if(key!=null){
            check(!ORIGINAL.containsKey(id)||key.equals(ORIGINAL.get(id)));
            check(nativeIds.putIfAbsent(key,id)==null);
        }
    }

    // Keep distinct 100/200-metre thresholds. Each is a compound setting in
    // LegacyPdkRegionRules.normalizeRestrictions, never a standalone GPS toggle.
    private List<Integer> matches(Map<String,Object> option,boolean legacy){
        Object value=option.get("value");
        var ids=new LinkedHashSet<Integer>();
        for(String key:List.of("ruleId","openingSharedRuleId")){
            Object identity=option.get(key);
            if(identity instanceof Number n && rules.containsKey(n.intValue()))ids.add(n.intValue());
        }
        if(value instanceof String name){
            if(nativeIds.containsKey(name))ids.add(nativeIds.get(name));
            if(legacy){
                var mapped=switch(name){
                    case "same_ip_blocked" -> List.of(IP);
                    case "chat_forbidden" -> List.of(CHAT);
                    case "items_forbidden" -> List.of(ITEMS);
                    case "same_location_blocked","within_100m_blocked","within_200m_blocked" -> List.of(GPS,DISTANCE);
                    default -> List.<Integer>of();
                };
                if(!mapped.isEmpty()){
                    check(ids.isEmpty());
                    mapped.stream().filter(rules::containsKey).forEach(ids::add);
                    return List.copyOf(ids);
                }
            }
        }
        check(ids.size()<=1);
        return List.copyOf(ids);
    }

    private boolean field(Map<String,Object> row,long gameId,boolean xml){
        String key=String.valueOf(row.get("key"));
        if(key.equals("roomRestriction") || GROUP==(row.get("openingSharedGroupId") instanceof Number n?n.intValue():-1)
                || gameId==2002 && key.equals("rule_neijiang2002_0006"))return true;
        if(!xml || !key.equals("xmlGroup_"+row.get("xmlGroupId")) || !(row.get("options") instanceof List<?> options))return false;
        return options.stream().anyMatch(o->o instanceof Map<?,?> m && m.get("ruleId") instanceof Number n && rules.containsKey(n.intValue()));
    }

    private static final Map<Integer,String> TYPES = Map.of(GPS,"61",IP,"62",CHAT,"63",DISTANCE,"74",ITEMS,"75");
    private static final String SNAPSHOT = "_openingRestrictionV1";

    private boolean supported(long gameId,Object code,Object play) {
        return gameId>0 && gameId<=Integer.MAX_VALUE && GameIdentityPolicy.currentById((int)gameId)
                .filter(g->g.gameCode().equals(code)&&g.playVersion().equals(play)).isPresent();
    }

    Map<String,Object> project(long gameId,Object code,Object play,Map<String,Object> ui,boolean xml){
        if(rules.isEmpty() || !(ui.get("fields") instanceof List<?> fields))return ui;
        List<Object> output=new ArrayList<>();
        Map<String,Object> target=null;
        long order=0;
        for(Object raw:fields){
            var row=copy(raw);
            if(row.get("order") instanceof Number n)order=Math.max(order,n.longValue());
            check(!COMMON.equals(row.get("key")));
            if(Boolean.FALSE.equals(row.get("visible")) || !field(row,gameId,xml)){
                output.add(raw);
                continue;
            }
            check(target==null && ("checkbox".equals(row.get("control"))||"multi_select".equals(row.get("control"))));
            target=row;
        }
        boolean writableSource=target!=null;
        if(!writableSource)target=new LinkedHashMap<>(Map.of("key",COMMON,"control","checkbox","disabled",true,"options",List.of()));
        check(target.get("options") instanceof List<?>);
        var signed=(List<?>)target.get("options");
        check(!writableSource||!signed.isEmpty());
        var choices=new ArrayList<Map<String,Object>>();
        Set<String> values=new HashSet<>();
        Set<Integer> covered=new HashSet<>();
        // Aliases are part of the published PDK contract, never inferred from a title or an ID range.
        boolean legacy="roomRestriction".equals(target.get("key")) && gameId>0 && gameId<=Integer.MAX_VALUE
                && GameIdentityPolicy.currentById((int)gameId).map(g->"poker:pao-de-kuai".equals(g.family())).orElse(false);
        for(Object raw:signed){
            var option=copy(raw);
            check(option.get("value")!=null && values.add(option.get("value").toString()));
            var ids=matches(option,legacy);
            if(ids.size()==1){
                check(covered.add(ids.getFirst()));
                option.put("openingSharedRuleId",ids.getFirst());
                option.put("label",rules.get(ids.getFirst()).getAttribute("memo"));
            }else if(!trusteeAlias.isEmpty() && trusteeAlias.equals(option.get("value"))){
                option.put("label",trusteeTitle);
            }else{
                // Retired regional switches are not choices for a new room.
                continue;
            }
            choices.add(Collections.unmodifiableMap(option));
        }
        // Candidate positions are one-based in the signed schema. Rebind by value after removal.
        if(target.get("defaultCandidateIndexes") instanceof List<?> indexes){
            var retained=new ArrayList<Integer>();
            for(Object item:indexes){
                int at=((Number)item).intValue()-1;
                check(at>=0 && at<signed.size());
                Object original=copy(signed.get(at)).get("value");
                for(int i=0;i<choices.size();i++)if(Objects.equals(choices.get(i).get("value"),original))retained.add(i+1);
            }
            target.put("defaultCandidateIndexes",List.copyOf(retained));
        }
        if(target.get("defaultValue") instanceof List<?> defaults)
            target.put("defaultValue",defaults.stream().filter(v->choices.stream().anyMatch(o->Objects.equals(o.get("value"),v))).toList());
        for(var entry:rules.entrySet()){
            int id=entry.getKey();
            if(covered.contains(id))continue;
            var source=entry.getValue();
            check(values.add(Integer.toString(id)));
            String reason=source.getAttribute("unavailableReason").trim();
            if(reason.isEmpty())reason="该玩法未发布此选项";
            boolean enabled=supported(gameId,code,play) && source.getAttribute("runtimeType").equals(TYPES.get(id))
                    && (!writableSource || !Boolean.TRUE.equals(target.get("disabled")));
            if(enabled){
                if(!writableSource)target.put("disabled",false);
                choices.add(Map.of("label",source.getAttribute("memo"),"value",id,"openingSharedRuleId",id,
                        "disabled",false,"openingCommonInput",true));
            }else choices.add(Map.of("label",source.getAttribute("memo"),"value",id,"openingSharedRuleId",id,
                    "disabled",true,"helpText",reason));
        }
        // Wire values and default indexes stay in signed order. Only the view uses this projection.
        target.put("label",footerTitle);
        target.put("openTitle",footerTitle);
        target.put("openingFooter",rules.entrySet().stream().map(entry ->
                Map.of("id",entry.getKey(),"label",entry.getValue().getAttribute("memo"))).toList());
        if(!trusteeAlias.isBlank())target.put("openingTrusteeAlias",trusteeAlias);
        if(!trusteeTitle.isBlank())target.put("openingTrusteeTitle",trusteeTitle);
        if(!xml && trusteeId>0 && nativeClock(fields)==null)
            target.put("openingTrusteeSeconds",DEFAULT_SECONDS);
        target.put("openingSharedGroupId",GROUP);
        target.put("order",Math.addExact(order,1L));
        target.put("options",List.copyOf(choices));
        projectPresentation(gameId,output);
        // Native legacy switches and XML operation groups keep their original protocol.
        if(trusteeId>0 && !hasTrustee(fields)){
            output.add(Map.of("key",TOGGLE,"label",trusteeTitle,"control","checkbox",
                    "openingTrustee",true,"defaultValue",trusteeDefault?List.of(trusteeId):List.of(),
                    "options",List.of(Map.of("label",trusteeTitle,"value",trusteeId))));
        }
        output.add(Collections.unmodifiableMap(target));
        var result=new LinkedHashMap<>(ui);
        result.put("fields",List.copyOf(output));
        return Collections.unmodifiableMap(result);
    }

    /** Split only newly published integer IDs. The original validator still checks every regional value. */
    private boolean hasTrustee(List<?> fields){
        for(Object raw:fields){
            var f=copy(raw);
            if(Boolean.FALSE.equals(f.get("visible"))||Boolean.TRUE.equals(f.get("disabled")))continue;
            if(!(f.get("options") instanceof List<?> options))continue;
            for(Object option:options){
                var o=copy(option);
                if(!Boolean.TRUE.equals(o.get("disabled")) && (Integer.valueOf(71).equals(o.get("runtimeType"))
                        || !trusteeAlias.isEmpty() && trusteeAlias.equals(o.get("value"))))return true;
            }
        }
        return false;
    }

    private boolean existingPresentation(Map<String,Object> row){
        return PRESENTATION.equals(row.get("key")) || row.get("options") instanceof List<?> options
                && !options.isEmpty() && options.stream().allMatch(o->Integer.valueOf(64).equals(copy(o).get("runtimeType")));
    }

    private void projectPresentation(long gameId,List<Object> fields){
        if(presentations.isEmpty())return;
        boolean hidden=hiddenPresentation.contains(Long.toString(gameId));
        boolean found=false;
        for(var it=fields.listIterator();it.hasNext();){
            var row=copy(it.next());
            if(popupKeys.contains(row.get("key"))){it.remove();continue;}
            if(!existingPresentation(row))continue;
            check(!found);
            found=true;
            if(hidden){it.remove();continue;}
            row.put("label",presentationTitle);
            row.put("openingPresentation",true);
            if(!PRESENTATION.equals(row.get("key"))){
                var projected=new ArrayList<Map<String,Object>>();
                for(Object raw:(List<?>)row.get("options")){
                    var option=copy(raw);
                    var params=(List<?>)option.get("parameters");
                    check(params!=null && params.size()==1 && params.getFirst() instanceof Number);
                    var label=presentationLabels.get(((Number)params.getFirst()).intValue());
                    check(label!=null);
                    option.put("label",label);
                    projected.add(Map.copyOf(option));
                }
                row.put("options",List.copyOf(projected));
            }
            it.set(Collections.unmodifiableMap(row));
        }
        if(!found&&!hidden)fields.add(Map.of("key",PRESENTATION,"label",presentationTitle,
                "control","radio","visible",true,"options",List.copyOf(presentations),
                "defaultValue",presentationDefault,"openingPresentation",true));
    }

    Selection select(long gameId,Object code,Object play,Map<String,Object> schema,boolean xml,Map<String,Object> input){
        if(input.containsKey(SNAPSHOT)||input.containsKey(LOCK)||input.containsKey(CLOCK)||input.containsKey(RoomTrusteeClock.LOCK)||input.containsKey("timeoutCounts")||input.containsKey("hostingSeats"))throw bad();
        var selection=split(gameId,code,play,schema,xml,input);
        if(xml || trusteeId<=0 || !(schema.get("fields") instanceof List<?> fields)
                || !supported(gameId,code,play))return selection;
        boolean alias=false,aliasOff=false;
        for(Object raw:fields){
            var row=copy(raw);
            if(field(row,gameId,false) && !trusteeAlias.isEmpty() && row.get("options") instanceof List<?> opts
                    && opts.stream().map(SharedOpeningRestrictions::copy).anyMatch(o->trusteeAlias.equals(o.get("value")))){
                String name=(String)row.get("key");
                Object selected=input.getOrDefault(name,row.get("defaultValue"));
                alias=selected instanceof Collection<?> values && values.contains(trusteeAlias);
                aliasOff=!alias;
            }
        }
        if(aliasOff)return new Selection(selection.regional(),selection.ids(),selection.meters(),selection.presentation(),-1);
        if(!alias && (selection.trustee()==null || selection.trustee()<1))return selection;
        var clock=nativeClock(fields);
        var regional=new LinkedHashMap<>(selection.regional());
        if(clock!=null){
            String name=(String)clock.get("key");
            if(regional.containsKey(name)){
                if(!(regional.get(name) instanceof Number n) || n.intValue()<=0)throw bad();
            }else if(!(clock.get("defaultValue") instanceof Number n) || n.intValue()<=0){
                int choice=Integer.MAX_VALUE;
                for(Object raw:(List<?>)clock.get("options")){
                    var option=copy(raw);
                    if(Boolean.TRUE.equals(option.get("disabled")) || !(option.get("value") instanceof Number n)
                            || n.intValue()<1)continue;
                    choice=n.intValue();
                    break;
                }
                if(choice==Integer.MAX_VALUE)throw bad();
                regional.put(name,choice);
            }
        }
        int misses=trusteeThreshold;
        for(Object raw:fields){
            var row=copy(raw);
            if(!Set.of("hostingMissThreshold","autoOperateAfterTimeouts").contains(row.get("key")))continue;
            var setting=regional.getOrDefault((String)row.get("key"),row.get("defaultValue"));
            if(setting instanceof Number n && n.intValue()>0)misses=n.intValue();
        }
        return new Selection(Collections.unmodifiableMap(regional),selection.ids(),selection.meters(),
                selection.presentation(),misses,clock==null?DEFAULT_SECONDS:null);
    }

    private static Map<String,Object> nativeClock(List<?> fields){
        for(Object raw:fields){
            var f=copy(raw);
            if(f.get("key") instanceof String key && CLOCK_FIELDS.contains(key)
                    && !Boolean.TRUE.equals(f.get("disabled")) && !Boolean.FALSE.equals(f.get("visible")))return f;
        }
        return null;
    }

    private Selection split(long gameId,Object code,Object play,Map<String,Object> schema,boolean xml,Map<String,Object> input){
        if(input.containsKey(TOGGLE)){
            if(!supported(gameId,code,play)||trusteeId<=0||!(schema.get("fields") instanceof List<?> fields)
                ||hasTrustee(fields)||!(input.get(TOGGLE) instanceof List<?> values)||values.size()>1)throw bad();
            if(!values.isEmpty() && !Integer.valueOf(trusteeId).equals(values.getFirst())
                && !Long.valueOf(trusteeId).equals(values.getFirst()))throw bad();
            var plain=new LinkedHashMap<>(input);
            plain.remove(TOGGLE);
            var selection=split(gameId,code,play,schema,xml,plain);
            return new Selection(selection.regional(),selection.ids(),selection.meters(),selection.presentation(),
                    values.isEmpty()?-1:trusteeThreshold);
        }
        if(!supported(gameId,code,play)||rules.isEmpty())return Selection.unchanged(input);
        if(!presentations.isEmpty() && input.containsKey(PRESENTATION)
                && schema.get("fields") instanceof List<?> list && list.stream().map(SharedOpeningRestrictions::copy)
                    .noneMatch(this::existingPresentation)){
            if(hiddenPresentation.contains(Long.toString(gameId)) || !(input.get(PRESENTATION) instanceof String value)
                    || presentations.stream().noneMatch(o->value.equals(o.get("value"))))throw bad();
            var regional=new LinkedHashMap<>(input);
            regional.remove(PRESENTATION);
            for(Object raw:list){
                var row=copy(raw);
                if(!popupKeys.contains(row.get("key")))continue;
                String key=(String)row.get("key");
                if(regional.containsKey(key) || !(row.get("options") instanceof List<?> opts) || opts.size()!=1)throw bad();
                regional.put(key,"POPUP".equals(value)?List.of(copy(opts.getFirst()).get("value")):List.of());
            }
            var selection=split(gameId,code,play,schema,xml,regional);
            return new Selection(selection.regional(),selection.ids(),selection.meters(),value,null);
        }
        var ui=project(gameId,code,play,schema,xml);
        if(ui==schema)return Selection.unchanged(input);
        var row=copy(((List<?>)ui.get("fields")).getLast());
        String key=(String)row.get("key");
        if(Boolean.TRUE.equals(row.get("disabled")))return Selection.unchanged(input);
        Object raw=input.getOrDefault(key,row.get("defaultValue"));
        if(raw==null && !input.containsKey(key))return Selection.unchanged(input);
        if(!(raw instanceof List<?> values))throw bad();
        var options=((List<?>)row.get("options")).stream().map(SharedOpeningRestrictions::copy).toList();
        var ids=new TreeSet<Integer>();
        var regional=new ArrayList<Object>();
        var seen=new HashSet<String>();
        for(Object value:values){
            if(value==null || !seen.add(value.toString()))throw bad();
            var opt=options.stream().filter(o->o.get("value").toString().equals(value.toString())).findFirst().orElseThrow(SharedOpeningRestrictions::bad);
            if(Boolean.TRUE.equals(opt.get("disabled")))throw bad();
            if(Boolean.TRUE.equals(opt.get("openingCommonInput"))){
                if(!(value instanceof Integer || value instanceof Long))throw bad();
            }else regional.add(value);
            if(opt.get("openingSharedRuleId") instanceof Integer id && TYPES.containsKey(id))ids.add(id);
            if(opt.get("openingSharedRuleIds") instanceof List<?> combined)
                for(Object id:combined)if(id instanceof Integer n && TYPES.containsKey(n))ids.add(n);
        }
        var clean=new LinkedHashMap<>(input);
        if(key.equals(COMMON))clean.remove(key);
        else if(input.containsKey(key))clean.put(key,List.copyOf(regional));
        int meters=seen.contains("within_200m_blocked")?200:seen.contains("within_100m_blocked")?100:
                seen.contains("same_location_blocked")?0:300;
        return new Selection(clean,List.copyOf(ids),meters);
    }

    // A retry of a pre-upgrade request must reproduce its original hash. Never
    // strip an explicit new choice merely to make another request look identical.
    static LobbyRoomCreateSaga.Command validated(javax.sql.DataSource db,LobbyRoomCreateSaga.Command command,
                                                Map<String,Object> normalized){
        var current=command.withValidatedRules(normalized);
        boolean template=command.creationOrigin()==LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY;
        // The original template endpoint supplied neither GPS nor the transport address.
        var old=template?new LobbyRoomCreateSaga.Command(command.accountId(),command.requestId(),command.roomId(),
                command.gameId(),command.playVersion(),command.ruleRevision(),command.clientVersion(),command.stateVersion(),
                command.rules(),command.scope(),Map.of(),command.traceId(),command.creationOrigin(),command.requestHash()):command;
        if(!normalized.containsKey(SNAPSHOT))return old.withValidatedRules(normalized);
        if(command.rules().containsKey(COMMON)
                || command.rules().get("roomRestriction") instanceof Collection<?> selected
                && selected.stream().anyMatch(Number.class::isInstance))return current;
        var prior=new LinkedHashMap<>(normalized);
        prior.remove(SNAPSHOT);
        var original=old.withValidatedRules(prior);
        try(var c=db.getConnection();var q=c.prepareStatement("""
                SELECT request_hash, request_id FROM aoo_room_create_saga
                WHERE request_id=? AND account_id=? AND room_id=? AND game_id=? AND play_version=?
                """)){
            bind(q,command);
            try(var row=q.executeQuery()){
                if(row.next() && command.requestId().equals(row.getString(2)) && original.requestHash().equals(row.getString(1)))return original;
                return current;
            }
        }catch(java.sql.SQLException e){throw new IllegalStateException("cannot verify original opening request",e);}
    }

    private static void bind(java.sql.PreparedStatement q,LobbyRoomCreateSaga.Command cmd)throws java.sql.SQLException{
        q.setString(1,cmd.requestId());
        q.setLong(2,cmd.accountId());
        q.setLong(3,cmd.roomId());
        q.setInt(4,cmd.gameId());
        q.setString(5,cmd.playVersion());
    }

    // Pending scans replay a canonical body. Only the persisted, provenance-checked
    // command may cross this boundary. Never apply caller-provided snapshot fields.
    @SuppressWarnings("unchecked")
    static LobbyRoomCreateSaga.Command restorePending(javax.sql.DataSource db,com.fasterxml.jackson.databind.ObjectMapper json,
                                                      LobbyRoomCreateSaga.Command command){
        if(!command.rules().containsKey(SNAPSHOT))return null;
        try(var c=db.getConnection();var q=c.prepareStatement("""
                SELECT request_id,request_hash,request_json FROM aoo_room_create_saga
                WHERE request_id=? AND account_id=? AND room_id=? AND game_id=? AND play_version=?
                AND step IN ('STARTED','RESERVED','REGISTERED','AUTHORITY_CREATED','COMPENSATION_PENDING')
                """)){
            bind(q,command);
            try(var row=q.executeQuery()){
                if(!row.next()||!command.requestId().equals(row.getString(1)))throw bad();
                String hash=row.getString(2);
                Map<String,Object> body=json.readValue(row.getString(3),Map.class);
                if(!RoomCreateConfirmedEvidence.hasProvenance(body,command.requestId(),hash))throw bad();
                body.remove(RoomCreateConfirmedEvidence.MARKER);
                if(!command.equals(LobbyRoomCreateSaga.Command.parse(command.accountId(),command.requestId(),
                        body,command.creationOrigin())))throw bad();
                return RoomCreateConfirmedEvidence.validateRequest(json,body,command.requestId(),hash,
                        command.accountId(),command.roomId(),command.gameId(),command.playVersion());
            }
        }catch(HallError e){throw e;}
        catch(Exception e){throw new IllegalStateException("cannot verify stored opening restrictions",e);}
    }

    private static HallError bad(){return HallError.bad("HALL_RULE_VALUE_INVALID","invalid common opening restriction");}

    record Selection(Map<String,Object> regional,List<Integer> ids,int meters,String presentation,Integer trustee,Integer seconds){
        Selection(Map<String,Object> regional,List<Integer> ids,int meters,String presentation,Integer trustee){
            this(regional,ids,meters,presentation,trustee,null);
        }
        Selection(Map<String,Object> regional,List<Integer> ids,int meters){this(regional,ids,meters,null,null);}
        static Selection unchanged(Map<String,Object> input){return new Selection(input,List.of(),300);}
        Map<String,Object> lock(Map<String,Object> normalized){
            if(ids.isEmpty() && presentation==null && trustee==null)return normalized;
            var result=new LinkedHashMap<>(normalized);
            if(trustee!=null)result.put(LOCK,trustee);
            if(trustee!=null && trustee>0)RoomTrusteeClock.lock(result,trustee,seconds);
            if(presentation!=null)result.put(PRESENTATION,presentation);
            if(!ids.isEmpty())result.put(SNAPSHOT,Map.of("ids",ids,"meters",meters));
            return Collections.unmodifiableMap(result);
        }
    }

    private static Map<String,Object> copy(Object object){
        check(object instanceof Map<?,?>);
        var out=new LinkedHashMap<String,Object>();
        ((Map<?,?>)object).forEach((k,v)->{check(k instanceof String);out.put((String)k,v);});
        return out;
    }

    private static void check(boolean valid){
        if(!valid)throw new HallError(503,"HALL_XML_CONFIGURATION_INVALID","ambiguous 5000 restriction mapping");
    }
}
