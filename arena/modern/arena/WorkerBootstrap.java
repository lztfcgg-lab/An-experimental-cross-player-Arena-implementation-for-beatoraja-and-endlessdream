package arena;

import bms.player.beatoraja.MainController;
import bms.player.beatoraja.ir.IRConnection;
import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import java.util.function.BiFunction;
import java.util.logging.Logger;

/** Connect the game's successful IR login to the shared in-game hook once per launch. */
public final class WorkerBootstrap {
    private WorkerBootstrap() {}

    public static void start(String name, BiFunction<IRConnection, String, ArenaRequest> session) {
        // The launcher can discover plugins well before it creates the game window.
        Thread attach = new Thread(() -> {
            Application app;
            while ((app = Gdx.app) == null) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            app.postRunnable(() -> {
                try {
                    MainController main = ArenaHost.controller(Gdx.app.getApplicationListener());
                    if (main == null || main.getIRStatus() == null) return;
                    for (MainController.IRStatus status : main.getIRStatus()) {
                        if (status == null || status.player == null || status.connection == null
                                || !name.equals(status.config.getIrname())) continue;
                        String id = status.player.id;
                        int width = main.getConfig().getResolution().width;
                        ArenaHost.customMessage = (renderer, text) -> ArenaNotice.add(renderer, text, width);
                        ArenaGame.installShared(status.connection, id, status.player.name,
                                session.apply(status.connection, id));
                        return;
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    Logger.getLogger("Arena").warning("Arena unavailable");
                }
            });
        }, "Arena bootstrap");
        attach.setDaemon(true);
        attach.start();
    }
}
