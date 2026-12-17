package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import javax.sql.DataSource;
import java.time.Clock;

/** Explicit, default-off wiring for the Hall and authenticated Gateway connection. */
public final class ChengduRematchRuntime {
    private ChengduRematchRuntime(){}
    @FunctionalInterface public interface TemplateAccess {
        boolean allows(long actor,long club,long union,String templateCode);
    }

    public static boolean enabledByOperator(){return ChengduRematchFeature.configured();}

    public static boolean mount(HttpServer server,DataSource db,Clock clock,ObjectMapper json,
                                JdbcLobbyRepository hall,LobbyRoomCreateSaga saga,LobbyRequestAuthenticator auth,
                                TemplateAccess templates){
        if(!enabledByOperator())return false;
        var sockets=new ChengduRematchSocketAuthority(db,clock,json);
        var bridge=new ChengduRematchAuthorityAdapter.ContinuationAuthority(){
            public boolean currentTemplateAllowed(java.sql.Connection c,ChengduRematchPolicy.Origin origin,
                                                  ChengduRematchPolicy.Viewer actor){
                return templates.allows(actor.accountId(),origin.scope().clubId(),origin.unionId(),origin.scope().templateCode());
            }
            public boolean currentSummaryConnection(java.sql.Connection c,long source,long epoch,
                                                    ChengduRematchPolicy.Viewer actor)throws java.sql.SQLException{
                return sockets.currentSummary(c,source,epoch,actor);
            }
            public boolean releaseTerminalSeat(long source,ChengduRematchPolicy.Viewer actor,String key){
                return sockets.oldSeatReleased(source,actor);
            }
            public String armFirstReady(ChengduRematchWorkflow.Authority.Admission seat,
                                        ChengduRematchPolicy.Viewer actor,String key){
                return sockets.armReady(seat,actor);
            }
        };
        var source=new ChengduRematchSourceReader(json);
        var workflow=new ChengduRematchWorkflow(db,clock,source,new ChengduRematchAuthorityAdapter(hall,saga,bridge));
        boolean mounted=ChengduRematchHttp.mountIfEnabled(server,auth,workflow,json,
                exchange->java.util.Map.of("ipAddress",exchange.getRemoteAddress().getAddress().getHostAddress()));
        if(mounted)new ChengduRematchExpiryWorker(db,clock,workflow).start();
        return mounted;
    }
}
