
package ww.sample;

import ww.xml.Sample;

/**
 * 类说明：地区规则配置
 * @author
 *
 */
public class ChessAreaRuleSample extends Sample
{
    /** 规则ID*/
    private int[] rule;

    /** 是否复选框*/
    private boolean isCheckBox;

    /** 默认选择规则的下标*/
    private int defaultIndex;

    /** 获取规则ID*/
    public int[] getRules()
    {
        return rule;
    }

    /** 是否复选框*/
    public boolean isCheckBox()
    {
        return isCheckBox;
    }

    /** 获取默认选择规则的下标*/
    public int getDefaultIndex()
    {
        return defaultIndex;
    }
}
