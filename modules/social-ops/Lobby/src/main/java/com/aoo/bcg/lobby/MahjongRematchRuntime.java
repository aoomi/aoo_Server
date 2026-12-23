package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import javax.sql.DataSource;
import java.time.Clock;

/** Explicit, default-off wiring for the Hall and authenticated Gateway connection. */
public final class MahjongRematchRuntime {
    private MahjongRematchRuntime(){}
    @FunctionalInterface public interface TemplateAccess {
        boolean allows(long actor,long club,long union,String templateCode);
    }

    public static boolean enabledByOperator(){return MahjongRematchFeature.configured();}

    public static boolean mount(HttpServer server,DataSource db,Clock clock,ObjectMapper json,
                                JdbcLobbyRepository hall,LobbyRoomCreateSaga saga,LobbyRequestAuthenticator auth,
                                TemplateAccess templates){
        if(!enabledByOperator())return false;
        var sockets=new MahjongRematchSocketAuthority(db,clock,json);
        var bridge=new MahjongRematchAuthorityAdapter.ContinuationAuthority(){
            public boolean currentTemplateAllowed(java.sql.Connection c,MahjongRematchPolicy.Origin origin,
                                                  MahjongRematchPolicy.Viewer actor){
                return templates.allows(actor.accountId(),origin.scope().clubId(),origin.unionId(),origin.scope().templateCode());
            }
            public boolean currentSummaryConnection(java.sql.Connection c,long source,long epoch,
                                                    MahjongRematchPolicy.Viewer actor)throws java.sql.SQLException{
                return sockets.currentSummary(c,source,epoch,actor);
            }
            public boolean releaseTerminalSeat(long source,MahjongRematchPolicy.Viewer actor,String key){
                return sockets.oldSeatReleased(source,actor);
            }
            public String armFirstReady(MahjongRematchWorkflow.Authority.Admission seat,
                                        MahjongRematchPolicy.Viewer actor,String key){
                return sockets.armReady(seat,actor);
            }
        };
        var source=new MahjongRematchSourceReader(json);
        var workflow=new MahjongRematchWorkflow(db,clock,source,new MahjongRematchAuthorityAdapter(hall,saga,bridge));
        boolean mounted=MahjongRematchHttp.mountIfEnabled(server,auth,workflow,json,
                exchange->java.util.Map.of("ipAddress",exchange.getRemoteAddress().getAddress().getHostAddress()));
        if(mounted)new MahjongRematchExpiryWorker(db,clock,workflow).start();
        return mounted;
    }
}
