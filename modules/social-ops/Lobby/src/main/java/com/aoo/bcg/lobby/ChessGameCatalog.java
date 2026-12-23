package com.aoo.bcg.lobby;

import com.aoo.bcg.common.config.RuntimeConfigKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Game visibility and ordering come from the original allgame table. */
final class ChessGameCatalog {
    private final List<Map<String,Object>> rows;

    static ChessGameCatalog configured() {
        String directory=System.getProperty(RuntimeConfigKey.CONFIG_XML_DIR.canonicalName(),System.getenv().getOrDefault("AOO_CONFIG_XML_DIR","config/xml"));
        Path file=Path.of(directory).resolve("chessGame_1_allgame.xml");
        return Files.exists(file)?new ChessGameCatalog(file):null;
    }

    ChessGameCatalog(Path file) {
        try {
            var factory=DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities",false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            factory.setXIncludeAware(false);factory.setExpandEntityReferences(false);
            Element root;
            try(var input=Files.newInputStream(file)){root=factory.newDocumentBuilder().parse(input).getDocumentElement();}
            if(!root.getTagName().equals("objects"))throw new IllegalArgumentException("allgame root must be objects");
            List<Map<String,Object>> loaded=new ArrayList<>();
            Set<Integer> keys=new HashSet<>(),sids=new HashSet<>();Set<Long> ids=new HashSet<>();
            for(var node=root.getFirstChild();node!=null;node=node.getNextSibling()) {
                if(!(node instanceof Element row))continue;
                boolean legacy=row.getTagName().equals("sample");
                boolean split=row.getTagName().equals("game") && row.hasAttribute("fixedPlayers");
                if(!legacy&&!split)continue;
                int key=Integer.parseInt(required(row,legacy?"key":"legacyKey"));
                // The extra variants reference the original sample; they do not own its legacy key.
                if(legacy && !keys.add(key))throw new IllegalArgumentException("duplicate allgame key");
                if((legacy || row.hasAttribute("sid"))
                        && !sids.add(Integer.parseInt(required(row,"sid"))))
                    throw new IllegalArgumentException("duplicate allgame sid");
                String active=required(row,"isActive");
                if(!Set.of("0","1").contains(active))throw new IllegalArgumentException("isActive must be 0 or 1");
                if(active.equals("0"))continue;
                Map<String,Object> value=new LinkedHashMap<>();
                for(String name:List.of("gameCode","displayName","categoryCode","familyCode","playVersion",
                        "classificationRegionCode","classificationName","regionType","regionScope","sourceModule",
                        "compatibilityFloor","snapshotSchemaVersion","cardCodecVersion","eventInterpreterVersion","protocolVersion"))
                    value.put(name,required(row,name));
                long id=positive(row,"gameId");
                if(!ids.add(id))throw new IllegalArgumentException("duplicate active gameId");
                if(split && !XmlGameConfigurationRepository.splitChengdu(row,key))
                    throw new IllegalArgumentException("invalid split catalog identity");
                if(key!=Integer.parseInt(required(row,"area"))*10000+Integer.parseInt(required(row,"type")))
                    throw new IllegalArgumentException("allgame area/type identity mismatch");
                value.put("gameId",id);value.put("releaseId",positive(row,"releaseId"));
                value.put("indexGeneration",positive(row,"indexGeneration"));value.put("cacheEpoch",value.get("indexGeneration"));
                value.put("sort",Integer.parseInt(required(row,"sort")));value.put("isActive",1);
                value.put("configurationSource","NEWSERVER_XML");
                loaded.add(Map.copyOf(value));
            }
            loaded.sort(Comparator.comparingInt(row->((Number)row.get("sort")).intValue()));
            rows=List.copyOf(loaded);
        }catch(Exception failure){throw new IllegalStateException("Cannot load chessGame_1_allgame.xml: "+file,failure);}
    }

    List<Map<String,Object>> catalog(String region,String version) {
        Objects.requireNonNull(region);Objects.requireNonNull(version);
        return rows.stream().filter(row->{String code=String.valueOf(row.get("classificationRegionCode"));
                    return region.equals("ALL")||code.equals("GLOBAL")||code.equals(region)||code.startsWith(region+"-");})
                .filter(row->compatible(version,String.valueOf(row.get("compatibilityFloor")))).toList();
    }
    List<Map<String,Object>> filters(String version) {
        Map<String,Map<String,Object>> result=new LinkedHashMap<>();
        result.put("ALL",Map.of("regionCode","ALL","regionType","ALL","displayName","全部玩法","depth",0));
        for(var row:catalog("ALL",version)) {
            String code=String.valueOf(row.get("classificationRegionCode"));
            result.putIfAbsent(code,Map.of("regionCode",code,"regionType",row.get("regionType"),
                    "displayName",row.get("classificationName"),"depth",code.split("-").length,"path",code));
        }
        return List.copyOf(result.values());
    }
    private static String required(Element row,String name) {
        String value=row.getAttribute(name);if(value.isBlank())throw new IllegalArgumentException("Missing allgame field "+name);
        return value;
    }
    private static long positive(Element row,String name) {
        long value=Long.parseLong(required(row,name));if(value<=0)throw new IllegalArgumentException("Invalid "+name);return value;
    }
    private static boolean compatible(String client,String floor) {
        try {
            String[] a=client.split("\\."),b=floor.split("\\.");
            for(int i=0;i<Math.max(a.length,b.length);i++) {
                int x=i<a.length?Integer.parseInt(a[i]):0,y=i<b.length?Integer.parseInt(b[i]):0;
                if(x!=y)return x>y;
            }
            return true;
        }catch(NumberFormatException invalid){return false;}
    }
}
