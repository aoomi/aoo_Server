package ww.jointdebuggingrobot;

import java.util.*;

/** Drivers propose ordinary intents. They cannot change cards, scores, clocks or authority state. */
public interface RobotGameDriver {
    record Action(String messageId, Map<String,Object> body) {
        public Action { Objects.requireNonNull(messageId);body=Map.copyOf(body); }
    }
    record Context(long accountId,int seat,long stateVersion,Map<String,Object> view,
                   Map<String,Object> authority,Map<String,Object> plannedAction) {}
    Optional<Action> next(Context context);
    @SuppressWarnings("unchecked") static Map<String,Object> map(Object value){return value instanceof Map<?,?> m?(Map<String,Object>)m:Map.of();}
    static List<Integer> integers(Object value){return value instanceof Collection<?> c?c.stream().filter(Number.class::isInstance).map(v->((Number)v).intValue()).toList():List.of();}
    static int number(Object value,int fallback){return value instanceof Number n?n.intValue():fallback;}
    static boolean containsSeat(Object value,int seat){return integers(value).contains(seat);}
}
