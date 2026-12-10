package ww.jointdebuggingrobot;

import java.util.*;
import static ww.jointdebuggingrobot.RobotGameDriver.*;

/** Shared ready/continue and optional legal-action planner for every provider. */
public class GenericRobotDriver implements RobotGameDriver {
    @Override public Optional<Action> next(Context c){
        Map<String,Object> view=c.view();
        if(ended(view))return Optional.empty();
        String phase=String.valueOf(view.get("phase"));
        if((phase.equals("WAITING")||phase.equals("LOBBY"))&&!Boolean.TRUE.equals(view.get("started"))){
            if(!containsSeat(view.getOrDefault("readySeats",c.authority().get("readySeats")),c.seat()))
                return Optional.of(new Action("common.room.ready_req",Map.of()));
            return Optional.empty();
        }
        boolean finished=Boolean.TRUE.equals(view.get("roundScored"))||Boolean.TRUE.equals(view.get("finished"));
        if(finished&&!"FLOATING".equals(String.valueOf(view.get("settlementPresentation")))&&!containsSeat(view.getOrDefault("continueSeats",c.authority().get("continueSeats")),c.seat()))
            return Optional.of(new Action("common.room.continue_req",Map.of()));
        if(!c.plannedAction().isEmpty())return Optional.of(new Action(String.valueOf(c.plannedAction().get("messageId")),map(c.plannedAction().get("body"))));
        return Optional.empty();
    }
    public static boolean ended(Map<String,Object> view){return Boolean.TRUE.equals(view.get("roomFinished"))
        ||Boolean.TRUE.equals(view.get("matchFinished"))||Boolean.TRUE.equals(view.get("roomTerminal"))
        ||Boolean.TRUE.equals(view.get("dissolved"))||Set.of("DISSOLVED","CLOSED").contains(String.valueOf(view.get("phase")));}
}
