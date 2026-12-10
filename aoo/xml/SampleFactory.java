
package ww.xml;

import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public class SampleFactory extends ObjParser
{
    public static final Sample EMPTY_ARRAY[] = new Sample[0];
    public static final String SID = "sid";
    private Map<Integer, Sample> sidMap;
    private Map<Integer, Sample> keyMap;
    private List<Sample> list;

    public SampleFactory(String path, String className) throws Exception
    {
    	sidMap = new HashMap<Integer, Sample>();
    	keyMap = new HashMap<Integer, Sample>();
        list = new ArrayList<Sample>();
        init(path, className);
    }

    public Sample getSampleBySid(int sid)
    {
        return sidMap.get(sid);
    }

    public Sample getSampleByKey(int key)
    {
        return keyMap.get(key);
    }
    
    public List<Sample> getList()
    {
        return list;
    }

    public Sample newSample(int sid)
    {
        Sample sample = getSampleBySid(sid);
        if (sample == null)
        {
        	return null;
        }
        else
        {
        	return (Sample) sample.clone();
        }
    }

    public Sample[] newSamples(int start, int end)
    {
        if (start < 0)
        {
        	start = 0;
        }
        if (start >= end)
        {
        	return EMPTY_ARRAY;
        }
        Sample temp[] = new Sample[end - start];
        int i = start;
        for (int j = 0; i <= end; j++)
        {
            Sample s = getSampleBySid(i);
            if (s != null)
            {
            	temp[j] = (Sample) s.clone();
            }
            i++;
        }

        return temp;
    }

    public void init(String path, String className) throws Exception
    {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        dbf.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
        dbf.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        DocumentBuilder db = dbf.newDocumentBuilder();
        try (FileInputStream is = new FileInputStream(path)) {
            Document doc = db.parse(is);
            createSample(doc.getDocumentElement().getChildNodes(), className);
        }
    }

    private void createSample(NodeList childs, String className) throws Exception
    {
    	if (childs == null || childs.getLength() < 1)
    	{
    		return;
    	}
    	className = className.substring(0, 1).toUpperCase() + className.substring(1);
    	className = "ww.sample."+className+"Sample";
        for (int i = 0; i < childs.getLength(); i++)
        {
            Node person = childs.item(i);
            if (!person.getNodeName().equals("sample"))
                continue;
            if (person.getNodeType() == Node.ELEMENT_NODE)
            {
//                String className = person.getAttributes().getNamedItem("class").getNodeValue();
//                if (className == null || className.equals("") || className.equals("null"))
//                    continue;
                Sample c = (Sample) Class.forName(className).getDeclaredConstructor().newInstance();
                Map<String, Field> map = getField(c);
                int size = person.getAttributes().getLength();
                for (int k = 0; k < size; k++)
                {
                    Node pNode = person.getAttributes().item(k);
                    String name = pNode.getNodeName();
                    String value = pNode.getNodeValue();
                    Field f = map.get(name);
                    if (f == null)
                        continue;
                    setField(c, f, value);
                }
                c.init();
                list.add(c);
                sidMap.put(c.sid, c);
                keyMap.put(c.key, c);
            }
        }
    }
    
    public int getSize()
    {
        return list.size();
    }
}
