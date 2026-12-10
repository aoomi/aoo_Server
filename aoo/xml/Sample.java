
package ww.xml;

import ww.Script;

public class Sample implements Cloneable
{

    protected Sample()
    {
    }

    public void init()
    {
    }
    
    public int getUid()
    {
        return uid == 0 ? getSid() : uid;
    }

    public int getSid()
    {
        return sid;
    }

    protected void setSid(int sid)
    {
        this.sid = sid;
    }

    public boolean bindUid(int uid)
    {
        if (this.uid != 0)
        {
            return false;
        }
        else
        {
        	this.uid = uid;
            return true;
        }
    }

    public int getKey()
    {
    	return key;
    }
    
    public boolean isDirty()
    {
    	return dirty;
    }
    
    public void setDirty()
    {
    	dirty = true;
    }
    
    public Object bytesRead(Script data)
    {
        sid = data.getInt();
        return this;
    }

    public Object bytesReadUid(Script data)
    {
        uid = data.getInt();
        return this;
    }

    public void bytesWrite(Script data)
    {
        data.putInt(sid);
    }

    public void bytesWriteUid(Script data)
    {
        data.putInt(uid);
    }

    public Object copy(Object obj)
    {
        return obj;
    }

    public Object clone()
    {
        try
        {
            return copy(super.clone());
        }
        catch (CloneNotSupportedException e)
        {
            throw new RuntimeException((new StringBuilder(String.valueOf(getClass().getName()))).append(" clone, sid=").append(sid).toString(), e);
        }
    }

    public String toString()
    {
        return (new StringBuilder(String.valueOf(super.toString()))).append("[sid=").append(sid).append(", uid=").append(uid).append("]").toString();
    }

    int sid;
    int uid;
    int key;
    boolean dirty;
}
