
package ww;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;

public class Script
{

    /** 对象类型:空类型 */
    public static final int T_Null = 0;

    /** 对象类型:布尔型 */
    public static final int T_Boolean = 1;

    /** 对象类型:数值型 */
    public static final int T_Number = 2;

    /** 对象类型:字串型 */
    public static final int T_String = 3;

    /** 对象类型:长整型 */
    public static final int T_Long = 4;

    /** 对象类型:数组型 */
    public static final int T_Array = 5;

    /** 对象类型:byte[]型 */
    public static final int B_Arrays = 6;

    private ByteArrayInputStream bis;

    private DataInputStream dis;

    private ByteArrayOutputStream bos;

    private DataOutputStream dos;

    private int size;

    private byte[] data;

    public Script(byte[] data)
    {
        try
        {
            bis = new ByteArrayInputStream(data);
            dis = new DataInputStream(bis);
            dis.readByte();
            size = dis.readShort();
            bis.mark(0);
            this.data = data;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public boolean getBoolean()
    {
        try
        {
            if (dis.readByte() == T_Boolean)
            {
                return dis.readBoolean();
            }
            throw new RuntimeException("当前数据不是布尔值");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public int getInt()
    {
        try
        {
            if (dis.readByte() == T_Number)
            {
                return dis.readInt();
            }
            throw new RuntimeException("当前数据不是数字");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public float getFloat()
    {
        try
        {
            if (dis.readByte() == T_Number)
            {
                return Float.intBitsToFloat(dis.readInt());
            }
            throw new RuntimeException("当前数据不是数字");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public String getString()
    {
        try
        {
            if (dis.readByte() == T_String)
            {
                return dis.readUTF();
            }
            throw new RuntimeException("当前数据不是字串");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }

    }

    public String getWebString()
    {
        try
        {
            if (dis.readByte() == T_String)
            {
                return URLDecoder.decode(dis.readUTF(), "UTF-8");
            }
            throw new RuntimeException("当前数据不是字串");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }

    }
    
    public long getLong()
    {
        try
        {
            if (dis.readByte() == T_Long)
            {
                return dis.readLong();
            }
            throw new RuntimeException("当前数据不是数字");
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public byte[] getBytes()
    {
        try
        {
            int n = dis.readInt();
            byte[] bytes = new byte[n];
            dis.read(bytes);
            return bytes;
        }
        catch (Exception e)
        {
            e.printStackTrace();
        }
        throw new RuntimeException();
    }

    public Object getObject()
    {
        try
        {
            byte[] data = getBytes();
            ByteArrayInputStream bis = new ByteArrayInputStream(data);
            ObjectInputStream ois = new ObjectInputStream(bis);
            return ois.readObject();
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void reset()
    {
        bis.reset();
    }

    public byte[] getArray()
    {
        return data;
    }

    public Script()
    {
        try
        {
            bos = new ByteArrayOutputStream();
            dos = new DataOutputStream(bos);
            dos.writeByte(T_Array);
            dos.writeShort(0);
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putScript(byte[] script)
    {
        try
        {
            dos.write(script, 3, script.length - 3);
            size += ((script[1] & 0xff) << 8) | (script[2] & 0xff);
            data = null;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putScript(Script script)
    {
        putScript(script.toArray());
    }

    public void putByte(int val)
    {
        try
        {
            dos.writeByte(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putBoolean(boolean val)
    {
        try
        {
            dos.writeByte(T_Boolean);
            dos.writeBoolean(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putInt(int val)
    {
        try
        {
            dos.writeByte(T_Number);
            dos.writeInt(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putFloat(float val)
    {
        putInt(Float.floatToIntBits(val));
    }

    public void putString(String val)
    {
        try
        {
            dos.writeByte(T_String);
            dos.writeUTF(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putWebString(String val)
    {
        try
        {
        	URLEncoder.encode(val, "UTF-8");
            dos.writeByte(T_String);
            dos.writeUTF(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }
    
    public void putLong(long val)
    {
        try
        {
            dos.writeByte(T_Long);
            dos.writeLong(val);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putNull()
    {
        try
        {
            dos.writeByte(T_Null);
            size++;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public void putBytes(byte[] bytes)
    {
        try
        {
            dos.writeInt(bytes.length);
            dos.write(bytes);
            size++;
            return;
        }
        catch (Exception e)
        {
            e.printStackTrace();
        }
        throw new RuntimeException();
    }

    public void putObject(Object value)
    {
        try
        {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            ObjectOutputStream oos = new ObjectOutputStream(bos);
            oos.writeObject(value);
            oos.close();
            putBytes(bos.toByteArray());
        }
        catch (Exception e)
        {
            throw new RuntimeException();
        }
    }

    public void clear()
    {
        try
        {
            bos.reset();
            dos.writeByte(T_Array);
            dos.writeShort(0);
            size = 0;
            data = null;
            return;
        }
        catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }

    public synchronized byte[] toArray()
    {
        if (data == null)
        {
            data = bos.toByteArray();
            data[1] = (byte) (size >> 8);
            data[2] = (byte) (size & 0xff);
        }

        return data;
    }

    public Object clone() throws CloneNotSupportedException
    {
        return super.clone();
    }

}
