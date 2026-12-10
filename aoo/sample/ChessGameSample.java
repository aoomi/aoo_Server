
package ww.sample;

import ww.table.Table;

import ww.xml.Sample;

/**
 * 类说明:游戏配置
 * @author
 *
 */
public class ChessGameSample extends Sample
{
	private final static int TABLE_ID = 1;
	
	public static ChessGameSample getSampleByKey(int key)
	{
		return (ChessGameSample)Table.getSampleByKey(TABLE_ID, key);
	}
	
    /** 地区*/
    private int area;

    /** 类型*/
    private int type;
    
    /** 小结算看牌积分消耗*/
    private int smallSettlementLookPokerCost;
    
    /** 房卡消耗*/
    private int[] roomCardCost;

    /** 获取地区*/
    public int getArea()
    {
        return area;
    }
    
    /** 获取类型*/
    public int getType()
    {
        return type;
    }
    
    /** 获取小结算看牌积分消耗*/
    public int getSmallSettlementLookPokerCost()
    {
        return smallSettlementLookPokerCost;
    }
    
    /** 获取房卡消耗*/
    public int[] getRoomCardCost()
    {
        return roomCardCost;
    }

    private int ruleTable;
    public int getRuleTable() { return ruleTable; }

    private int roomCardTable;
    public int getRoomCardTable() { return roomCardTable; }

    private int isActive;
    public int getIsActive() { return isActive; }

    private int sort;
    public int getSort() { return sort; }

    private String format;
    public String getFormat() { return format; }

    private int gameId;
    public int getGameId() { return gameId; }

    private String gameCode;
    public String getGameCode() { return gameCode; }

    private String displayName;
    public String getDisplayName() { return displayName; }

    private String categoryCode;
    public String getCategoryCode() { return categoryCode; }

    private String familyCode;
    public String getFamilyCode() { return familyCode; }

    private String playVersion;
    public String getPlayVersion() { return playVersion; }

    private String enabled;
    public String getEnabled() { return enabled; }

    private String regionScope;
    public String getRegionScope() { return regionScope; }

    private String classificationRegionCode;
    public String getClassificationRegionCode() { return classificationRegionCode; }

    private String classificationName;
    public String getClassificationName() { return classificationName; }

    private String regionType;
    public String getRegionType() { return regionType; }

    private String sourceModule;
    public String getSourceModule() { return sourceModule; }

    private long releaseId;
    public long getReleaseId() { return releaseId; }

    private long indexGeneration;
    public long getIndexGeneration() { return indexGeneration; }

    private String compatibilityFloor;
    public String getCompatibilityFloor() { return compatibilityFloor; }

    private String endpoint;
    public String getEndpoint() { return endpoint; }

    private String bundle;
    public String getBundle() { return bundle; }

    private String scene;
    public String getScene() { return scene; }

    private String componentsJson;
    public String getComponentsJson() { return componentsJson; }

    private String bundleHash;
    public String getBundleHash() { return bundleHash; }

    private String bundleHashKind;
    public String getBundleHashKind() { return bundleHashKind; }

    private String roomMeasureKind;
    public String getRoomMeasureKind() { return roomMeasureKind; }

    private String smallSettleTemplate;
    public String getSmallSettleTemplate() { return smallSettleTemplate; }

    private String bigSettleTemplate;
    public String getBigSettleTemplate() { return bigSettleTemplate; }

    private String snapshotSchemaVersion;
    public String getSnapshotSchemaVersion() { return snapshotSchemaVersion; }

    private String cardCodecVersion;
    public String getCardCodecVersion() { return cardCodecVersion; }

    private String eventInterpreterVersion;
    public String getEventInterpreterVersion() { return eventInterpreterVersion; }

    private String protocolVersion;
    public String getProtocolVersion() { return protocolVersion; }

    private String referenceSource;
    public String getReferenceSource() { return referenceSource; }

    private int referenceGpsMinimumDistanceMeters;
    public int getReferenceGpsMinimumDistanceMeters() { return referenceGpsMinimumDistanceMeters; }

    private String fixedReferenceRuleIds;
    public String getFixedReferenceRuleIds() { return fixedReferenceRuleIds; }

    private int ruleDefinitionTable;
    public int getRuleDefinitionTable() { return ruleDefinitionTable; }

    private int commonRuleTable;
    public int getCommonRuleTable() { return commonRuleTable; }
}
