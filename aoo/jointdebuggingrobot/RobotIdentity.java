package ww.jointdebuggingrobot;

/** Permanent identity. A lease may end; the identity and profile must never be deleted. */
public record RobotIdentity(int slot, long accountId, String nickname) {
    public RobotIdentity {
        if (slot < 1 || accountId < 1 || nickname == null || nickname.isBlank())
            throw new IllegalArgumentException("invalid joint debugging robot identity");
    }
    public static String nickname(int slot) { return "联调机器人" + String.format(java.util.Locale.ROOT, "%03d", slot); }
}
