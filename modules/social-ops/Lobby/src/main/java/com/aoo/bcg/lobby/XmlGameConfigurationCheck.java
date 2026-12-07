package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** Offline mapping validation and release-input inspection; never connects to a database. */
public final class XmlGameConfigurationCheck {
    private XmlGameConfigurationCheck() {}
    public static void main(String[] args)throws Exception {
        if(args.length<2||args.length>3)throw new IllegalArgumentException("usage: XmlGameConfigurationCheck <XML directory> <game XML> [release-binding-output.xml]");
        var json=new ObjectMapper();var repository=new XmlGameConfigurationRepository(Path.of(args[0]),Path.of(args[1]),json);
        var rows=new ArrayList<Map<String,Object>>();
        for(var item:repository.catalog("ALL","999999.0.0")){
            var game=repository.require(((Number)item.get("gameId")).longValue(),null,String.valueOf(item.get("playVersion")),"999999.0.0");
            // Validate the complete client-default -> server-group -> runtime projection too.
            repository.normalize(game,Map.of());
            var row=new LinkedHashMap<>(item);row.put("sourceHash",game.sourceHash());rows.add(row);
        }
        System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("configurationSource","NEWSERVER_XML","games",rows)));
        if(args.length==3){
            var document=javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
            var root=document.createElement("xmlReleaseBindings");root.setAttribute("status","RELEASE_REBIND_REQUIRED");
            root.setAttribute("note","Not a signed publication; existing release IDs are references and must not be overwritten with changed content.");document.appendChild(root);
            for(var row:rows){var element=document.createElement("game");
                for(String key:java.util.List.of("gameId","gameCode","familyCode","playVersion","classificationRegionCode","releaseId","indexGeneration","sourceHash"))element.setAttribute(key,String.valueOf(row.get(key)));
                root.appendChild(element);
            }
            var factory=javax.xml.transform.TransformerFactory.newInstance();factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD,"");factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_STYLESHEET,"");
            var transformer=factory.newTransformer();transformer.setOutputProperty(javax.xml.transform.OutputKeys.INDENT,"yes");transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING,"UTF-8");
            transformer.transform(new javax.xml.transform.dom.DOMSource(document),new javax.xml.transform.stream.StreamResult(Path.of(args[2]).toFile()));
        }
    }
}
