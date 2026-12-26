package arena;

import bms.player.beatoraja.ir.IRPlayerData;

/** Call from the 0.8.8 IR adapter after authentication completes. */
public final class InProcess {
    private InProcess() {}

    public static void onLogin(Object owner, IRPlayerData player, ArenaRequest session) {
        if (player == null || session == null) {
            ArenaGame.disconnect(owner);
            return;
        }
        ArenaGame.installShared(owner, player.id, player.name, session);
    }

    public static void onLogout(Object owner) {
        ArenaGame.disconnect(owner);
    }
}
