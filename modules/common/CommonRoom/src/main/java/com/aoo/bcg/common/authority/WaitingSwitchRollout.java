package com.aoo.bcg.common.authority;

/** Operator opt-in on every Hall/Gateway in one local release; no gameplay flag. */
public enum WaitingSwitchRollout {
    OFF, DRAIN_V1, ENABLED_V1, MAC_IDLE_V1;
    public static WaitingSwitchRollout configured(){
        var key=com.aoo.bcg.common.config.RuntimeConfigKey.WAITING_TABLE_SWITCH_MODE;
        var mode=parse(System.getProperty(key.canonicalName(),System.getenv(key.environmentName())));
        // Existing pages can outlive the version probe. Limit V1 to a network
        // namespace shared only with the local isolated database and services.
        if(mode==ENABLED_V1) requireLoopbackOnly();
        if(mode==MAC_IDLE_V1) MacWaitingSwitchAdmission.requireMac();
        return mode;
    }
    public static WaitingSwitchRollout parse(String value){
        if(value==null||value.isBlank()||"off".equals(value))return OFF;
        return switch(value){
            case "drain-v1" -> DRAIN_V1;
            case "enabled-v1" -> ENABLED_V1;
            case "mac-idle-v1" -> MAC_IDLE_V1;
            default -> throw new IllegalArgumentException("invalid waiting switch rollout mode");
        };
    }
    public boolean acceptsNew(){return this==ENABLED_V1||this==MAC_IDLE_V1;}
    public boolean servesReceipts(){return this!=OFF;}
    /** No reads when OFF. Enabled/draining never waive an incomplete migration. */
    public void verifySchema(javax.sql.DataSource source){
        if(this==ENABLED_V1) {
            requireLoopbackOnly();
            requireFreshIsolatedDatabase(source);
        }
        if(this==MAC_IDLE_V1) MacWaitingSwitchAdmission.verify(source);
        else if(servesReceipts())WaitingSwitchSchemaProof.verify(source);
    }
    private static void requireLoopbackOnly(){
        try(var interfaces=java.net.NetworkInterface.networkInterfaces()){
            boolean found=false;
            for(var network:interfaces.toList()){
                if(!network.isUp())continue;
                if(!network.isLoopback())throw new IllegalStateException("waiting switch enabled-v1 blocked: legacy client cutover is not proven");
                found=true;
            }
            if(!found)throw new IllegalStateException("waiting switch requires loopback");
        }catch(java.net.SocketException e){
            throw new IllegalStateException("waiting switch network isolation unknown",e);
        }
    }
    // Both processes must boot before issuing any isolated session or opening
    // any table. No hot enable, restart with existing seats, or live DB grants.
    private static void requireFreshIsolatedDatabase(javax.sql.DataSource source){
        try(var connection=source.getConnection()){
            var url=connection.getMetaData().getURL();
            String expected="jdbc:mysql://127.0.0.1:3306/aoo_isolated_waiting_v1";
            if(!(expected.equals(url)||url!=null&&url.startsWith(expected+"?")))
                throw new IllegalStateException("waiting switch requires dedicated local database");
            try(var query=connection.prepareStatement("""
                    SELECT DATABASE(), @@port,
                      EXISTS(SELECT 1 FROM aoo_account_session),
                      EXISTS(SELECT 1 FROM aoo_hall_room),
                      EXISTS(SELECT 1 FROM aoo_account),
                      EXISTS(SELECT 1 FROM aoo_waiting_table_switch),
                      EXISTS(SELECT 1 FROM aoo_waiting_table_switch_witness),
                      EXISTS(SELECT 1 FROM aoo_legacy_seat_intent)
                    """);var row=query.executeQuery()){
                if(!row.next()||!"aoo_isolated_waiting_v1".equals(row.getString(1))
                        ||row.getInt(2)!=3306||row.getBoolean(3)||row.getBoolean(4)||row.getBoolean(5)
                        ||row.getBoolean(6)||row.getBoolean(7)||row.getBoolean(8))
                    throw new IllegalStateException("waiting switch requires fresh isolated boot");
            }
        }catch(java.sql.SQLException e){
            throw new IllegalStateException("waiting switch isolated database unproven: SQLState="+e.getSQLState()+" code="+e.getErrorCode());
        }
    }
}
