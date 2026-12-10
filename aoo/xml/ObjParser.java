
package ww.xml;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ObjParser
{

    public void setField(Object o, Field f, String value) throws InstantiationException, ClassNotFoundException
    {
        try
        {
            String[] str = null;
            if (value.trim().length() == 0)
                value = null;
            Class clazz = f.getType();
            String simpleName = clazz.getSimpleName();
            int shc = simpleName.hashCode();
            if (shc == (new String("boolean")).hashCode())
            {
                f.set(o, Integer.parseInt(value) > 0 ? true : false);
            }
            else if (shc == (new String("int")).hashCode())
            {
                f.set(o, Integer.parseInt(value));
            }
            else if (shc == (new String("double")).hashCode())
            {
                f.set(o, Double.parseDouble(value)); 
            }
            else if (shc == (new String("String")).hashCode())
            {
                f.set(o, value);
            }
            else if (shc == (new String("long")).hashCode())
            {
                f.set(o, Long.parseLong(value));
            }
            else if (shc == (new String("int[]")).hashCode())
            {
                int[] arrays = null;
                if (value != null)
                {
                    str = value.trim().split("\\|");
                    arrays = new int[str.length];
                    for (int i = 0; i < str.length; i++)
                    {
                        arrays[i] = Integer.parseInt(str[i]);
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("long[]")).hashCode())
            {
                long[] arrays = null;
                if (value != null)
                {
                    str = value.trim().split("\\|");
                    arrays = new long[str.length];
                    for (int i = 0; i < str.length; i++)
                    {
                        arrays[i] = Long.parseLong(str[i]);
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("double[]")).hashCode())
            {
            	double[] arrays = null;
                if (value != null)
                {
                    str = value.trim().split("\\|");
                    arrays = new double[str.length];
                    for (int i = 0; i < str.length; i++)
                    {
                        arrays[i] = Double.parseDouble(str[i]);
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("String[]")).hashCode())
            {
                String[] arrays = null;
                if (value != null)
                {
                    str = value.trim().split("\\|");
                    arrays = new String[str.length];
                    for (int i = 0; i < str.length; i++)
                    {
                        arrays[i] = str[i];
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("int[][]")).hashCode())
            {
                int[][] arrays = null;
                if (value != null)
                {
                    str = value.trim().split(";");
                    arrays = new int[str.length][];
                    for (int i = 0; i < str.length; i++)
                    {
                        String[] s = str[i].trim().split("\\|");
                        int[] a = new int[s.length];
                        for (int j = 0; j < s.length; j++)
                        {
                            a[j] = Integer.parseInt(s[j]);
                        }
                        arrays[i] = a;
                    }

                }

                f.set(o, arrays);
            }
            else if (shc == (new String("long[][]")).hashCode())
            {
                long[][] arrays = null;
                if (value != null)
                {
                    str = value.trim().split(";");
                    arrays = new long[str.length][];
                    for (int i = 0; i < str.length; i++)
                    {
                        String[] s = str[i].trim().split("\\|");
                        long[] a = new long[s.length];
                        for (int j = 0; j < s.length; j++)
                        {
                            a[j] = Long.parseLong(s[j]);
                        }
                        arrays[i] = a;
                    }

                }

                f.set(o, arrays);
            }
            else if (shc == (new String("double[][]")).hashCode())
            {
                double[][] arrays = null;
                if (value != null)
                {
                    str = value.trim().split(";");
                    arrays = new double[str.length][];
                    for (int i = 0; i < str.length; i++)
                    {
                        String[] s = str[i].trim().split("\\|");
                        double[] a = new double[s.length];
                        for (int j = 0; j < s.length; j++)
                        {
                            a[j] = Double.parseDouble(s[j]);
                        }
                        arrays[i] = a;
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("String[][]")).hashCode())
            {
                String[][] arrays = null;
                if (value != null)
                {
                    str = value.trim().split(";");
                    arrays = new String[str.length][];
                    for (int i = 0; i < str.length; i++)
                    {
                        String[] s = str[i].trim().split("\\|");
                        String[] a = new String[s.length];
                        for (int j = 0; j < s.length; j++)
                        {
                            a[j] = s[j];
                        }
                        arrays[i] = a;
                    }
                }
                f.set(o, arrays);
            }
            else if (shc == (new String("int[][][]")).hashCode())
            {
                int[][][] arrays = null;
                if (value != null)
                {
                    String[] sp = value.trim().split("#");
                    arrays = new int[sp.length][][];
                    for (int k = 0; k < sp.length; k++)
                    {
                        str = sp[k].trim().split(";");
                        int[][] b = new int[str.length][];
                        for (int i = 0; i < str.length; i++)
                        {
                            String[] s = str[i].trim().split("\\|");
                            int[] a = new int[s.length];
                            for (int j = 0; j < s.length; j++)
                            {
                                a[j] = Integer.parseInt(s[j]);
                            }
                            b[i] = a;
                        }
                        arrays[k] = b;
                    }
                }

                f.set(o, arrays);
            }
            else if (shc == (new String("long[][][]")).hashCode())
            {
                long[][][] arrays = null;
                if (value != null)
                {
                    String[] sp = value.trim().split("#");
                    arrays = new long[sp.length][][];
                    for (int k = 0; k < sp.length; k++)
                    {
                        str = sp[k].trim().split(";");
                        long[][] b = new long[str.length][];
                        for (int i = 0; i < str.length; i++)
                        {
                            String[] s = str[i].trim().split("\\|");
                            long[] a = new long[s.length];
                            for (int j = 0; j < s.length; j++)
                            {
                                a[j] = Long.parseLong(s[j]);
                            }
                            b[i] = a;
                        }
                        arrays[k] = b;
                    }
                }

                f.set(o, arrays);
            }
            else if (shc == (new String("List")).hashCode())
            {
                str = value.trim().split("\\|");
                List list = null;
                if (value != null)
                {
                    simpleName = f.getGenericType().toString();
                    shc = simpleName.hashCode();
                    if (shc == (new String("java.util.List<java.lang.Integer>")).hashCode())
                    {
                        list = new ArrayList<Integer>();
                        for (int i = 0; i < str.length; i++)
                        {
                            list.add(Integer.parseInt(str[i]));
                        }
                    }
                    else if (shc == (new String("java.util.List<java.lang.String>")).hashCode())
                    {
                        list = new ArrayList<String>();
                        for (int i = 0; i < str.length; i++)
                        {
                            list.add(str[i]);
                        }

                    }
                    else if (shc == (new String("java.util.List<java.util.List<java.lang.Integer>>")).hashCode())
                    {
                        list = new ArrayList<List<Integer>>();
                        str = value.trim().split(";");
                        for (int i = 0; i < str.length; i++)
                        {
                            String[] s = str[i].trim().split("\\|");
                            List ls = new ArrayList<Integer>();
                            for (int j = 0; j < s.length; j++)
                            {
                                ls.add(Integer.parseInt(s[j]));
                            }
                            list.add(ls);
                        }
                    }
                    else
                    {
                        list = new ArrayList<Object>();
                        String[] clazzStr = value.split(":");
                        for (int i = 0; i < clazzStr.length; i++)
                        {
                            str = clazzStr[i].split("\\|");
                            simpleName = f.getGenericType().toString();
                            simpleName = simpleName.substring(simpleName.indexOf("<") + 1, simpleName.length() - 1);
                            Object c = (Object) Class.forName(simpleName).newInstance();
                            Method[] methods = c.getClass().getMethods();
                            for (Method method : methods)
                            {
                                String mn = method.getName();
                                if (mn.hashCode() != "init".hashCode())
                                    continue;

                                /*Type[] types = method.getGenericParameterTypes();
                                for(Type te : types)
                                {
                                	int hc = te.hashCode();
                                	if("int".hashCode() == hc)
                                	{
                                		obj[count] = Integer.parseInt(str[count]);
                                		System.err.println("====233===="+obj[count]);
                                	}
                                	else if("class java.lang.String".hashCode() == hc)
                                	{
                                		obj[count] = str[count];
                                	}
                                	else if("long".hashCode() == hc)
                                	{
                                		obj[count] = Long.valueOf(str[count]);
                                	}
                                	count++;
                                }*/
                                try
                                {
                                    // 反射一个参数
                                    // method.invoke(c,(Object)str);
                                    // 反射多个参数
                                    method.invoke(c, str);
                                }
                                catch (InvocationTargetException e)
                                {
                                    throw new IllegalArgumentException("Cannot parse XML sample field", e);
                                }
                                break;
                            }
                            list.add(c);
                        }

                    }
                }
                f.set(o, list);
            }
        }
        catch (NumberFormatException e)
        {
            throw new IllegalArgumentException("Cannot parse XML sample field", e);
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException("Cannot parse XML sample field", e);
        }
        catch (IllegalAccessException e)
        {
            throw new IllegalArgumentException("Cannot parse XML sample field", e);
        }
    }

    public Map<String, Field> getField(Object object)
    {
        try
        {

            Map<String, Field> map = new HashMap<String, Field>();
            // 父类域
            Class clazz = object.getClass().getSuperclass();
            while (clazz.getDeclaredFields().length > 0)
            {
                Field[] fs = clazz.getDeclaredFields();
                for (Field f : fs)
                {
                    f.setAccessible(true);
                    String name = f.getName();
                    map.put(name, f);
                }
                clazz = clazz.getSuperclass();
            }
            // 子类域
            Field[] fileds = object.getClass().getDeclaredFields();
            for (Field f : fileds)
            {
                f.setAccessible(true);
                String name = f.getName();
                map.put(name, f);
            }
            return map;
        }
        catch (Exception e)
        {
            throw new IllegalArgumentException("Cannot inspect XML sample fields", e);
        }
    }
}
