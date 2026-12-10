
package ww.xml;

import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;

import org.dom4j.Document;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;

import ww.Toolkit;

/**
 * 类说明:XML SAX格式解析器
 * 
 * @author
 */
public class Profile
{

    private static HashMap<String, Profile> profileMap = new HashMap<String, Profile>();

    private Document document;

    /** 获取配置表 */
    public static Profile getProfile(String path)
    {
        synchronized (profileMap)
        {
            Profile profile = profileMap.get(path);
            if (profile == null)
            {
                profile = new Profile(path);
                profileMap.put(path, profile);
            }
            return profile;
        }
    }

    /** 读取指定配置文件 */
    public Profile(String path)
    {
        try
        {
            String conf = Toolkit.getCurrentPath() + "conf" + File.separator;
            FileInputStream fs = new FileInputStream(conf + path);
            document = new SAXReader().read(fs);
            fs.close();
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    /** 获取配置文档 */
    public Document getDocument()
    {
        return document;
    }

    /** 获取根节点*/
    public Element getElement()
    {
        return document.getRootElement();
    }

    public String getString(String type, String id, String arg1, String arg2)
    {
        return getString(type, id, arg1, arg2, null);
    }

    public String getString(String type, String id, String arg1)
    {
        return getString(type, id, arg1, null, null);
    }

    public String getString(String type, String id)
    {
        return getString(type, id, null, null, null);
    }

    public String getString(String type)
    {
        return document.getRootElement().element(type).getText();
    }

    public int getNumber(String type, String id)
    {
        return Integer.parseInt(getString(type, id));
    }

    public int getNumber(String type)
    {
        return Integer.parseInt(getString(type));
    }

    /** 获取字符串参数*/
    public String getString(String type, String id, String arg1, String arg2, String arg3)
    {
        String str = document.getRootElement().element(type).elementText(id);
        if (str == null)
            throw new IllegalArgumentException("type=" + type + ",id=" + id);

        if (arg1 != null)
            str = str.replaceAll("XXX", arg1);
        if (arg2 != null)
            str = str.replaceAll("YYY", arg2);
        if (arg3 != null)
            str = str.replaceAll("ZZZ", arg3);
        return str;
    }

    /** 获取字符串参数*/
    public String getString(String type, String id, String arg1, String arg2, String arg3, String arg4)
    {
        String str = document.getRootElement().element(type).elementText(id);
        if (str == null)
            throw new IllegalArgumentException("type=" + type + ",id=" + id);

        if (arg1 != null)
            str = str.replaceAll("XXX", arg1);
        if (arg2 != null)
            str = str.replaceAll("YYY", arg2);
        if (arg3 != null)
            str = str.replaceAll("ZZZ", arg3);
        if (arg4 != null)
            str = str.replaceAll("OOO", arg4);
        return str;
    }

}
