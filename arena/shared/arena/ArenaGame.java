package arena;

import bms.player.beatoraja.BMSPlayerMode;
import bms.player.beatoraja.MainController;
import bms.player.beatoraja.MainState;
import bms.player.beatoraja.ScoreData;
import bms.player.beatoraja.decide.MusicDecide;
import bms.player.beatoraja.play.BMSPlayer;
import bms.player.beatoraja.play.PlaySkin;
import bms.player.beatoraja.result.MusicResult;
import bms.player.beatoraja.select.MusicSelector;
import bms.player.beatoraja.select.bar.Bar;
import bms.player.beatoraja.select.bar.ContainerBar;
import bms.player.beatoraja.select.bar.SongBar;
import bms.player.beatoraja.song.SongData;
import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.utils.JsonValue;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static bms.player.beatoraja.skin.SkinProperty.TIMER_READY;

/** Render-thread integration with in-process beatoraja hosts. Network I/O belongs to ArenaApi. */
public final class ArenaGame implements Runnable {
    private static final Logger LOG = Logger.getLogger("Arena");
    private static final long START_GRACE_MS = 2_000L;
    private static volatile ArenaGame installed;
    private final ArenaApi api;
    private Object loginOwner;
    private MainController main;
    private ArenaHost host;
    private ArenaHost.Bars bars;
    private MusicSelector selector;
    private ArenaFolder folder;
    private String folderRound = "";
    private String folderSha = "";
    private boolean wasJoin, wasLeave;
    private boolean previouslyFocused, joiningGesture;
    private String notice = "";
    private long noticeUntil;
    private Attempt attempt;
    private long lastCommand;
    private boolean suspended;
    private Runnable removeSelectionListener;
    private boolean waitingForSelection;
    private boolean inRoom;

    private static final class ArenaFolder extends ContainerBar {
        private static final Bar[] EMPTY = new Bar[0];
        volatile Bar[] charts = EMPTY;
        ArenaFolder() {
            super("Arena", EMPTY);
            setSortable(false);
        }
        @Override public Bar[] getChildren() { return charts; }
        @Override public boolean isShowInvisibleChart() { return true; }
    }

    private static final class Attempt {
        final String round, sha;
        BMSPlayer player;
        boolean leftSelector;
        int finalEx;
        String terminal;
        long nextReady, nextScore, nextTerminal, nextHud;
        boolean startLocked;
        long startNanos;
        int shownSeconds = Integer.MIN_VALUE;
        Attempt(String round, String sha) {
            this.round = round;
            this.sha = sha;
            nextReady = nextScore = nextTerminal = nextHud = System.nanoTime();
        }

        // Freeze this round's chart zero. Later RTT samples only calibrate the next round.
        long remainingMs(long now, long deadlineMs, ArenaApi api) {
            if (!startLocked) {
                long remaining = deadlineMs - api.serverNowMs();
                // A late first reply can release READY immediately. Never seek past
                // the opening notes, even if the server is already in PLAYING.
                if (remaining < 0 && remaining >= -START_GRACE_MS) remaining = 0;
                startNanos = now + remaining * 1_000_000L;
                startLocked = true;
                return remaining;
            }
            long nanos = startNanos - now;
            return (nanos > 0 ? nanos + 999_999L : nanos) / 1_000_000L;
        }
    }

    private ArenaGame(ArenaApi api) { this.api = api; }

    public static synchronized void disconnect(Object owner) {
        if (installed != null && installed.loginOwner == owner) {
            ArenaGame previous = installed;
            installed = null;
            previous.retire();
        }
    }

    private void retire() {
        api.close();
        // A parked hook has no pending frame in which to remove its own listener.
        Application app = Gdx.app;
        if (app != null) app.postRunnable(this::detach);
    }

    private void detach() {
        if (removeSelectionListener != null) {
            removeSelectionListener.run();
            removeSelectionListener = null;
        }
        hideOverlay();
    }

    private void resumeSelection() {
        if (waitingForSelection && installed == this && Gdx.app != null) {
            waitingForSelection = false;
            Gdx.app.postRunnable(this);
        }
    }

    public static synchronized void installShared(Object owner, String id, String name, ArenaRequest session) {
        install(new ArenaApi(id, name, session), owner);
    }

    public static synchronized void install(ArenaApi api) {
        install(api, null);
    }

    private static void install(ArenaApi api, Object owner) {
        ArenaGame next = new ArenaGame(api);
        next.loginOwner = owner;
        ArenaGame previous = installed;
        installed = next;
        if (previous != null) previous.retire();
        // IR login can precede construction of LwjglApplication. The configuration UI can
        // also invoke login without ever starting a game in this JVM.
        Thread attach = new Thread(() -> {
            while (installed == next && Gdx.app == null) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (installed == next) Gdx.app.postRunnable(next);
        }, "Arena attach");
        attach.setDaemon(true);
        attach.start();
    }

    @Override public void run() {
        if (installed != this) return;
        try {
            if (main == null) {
                Application app = Gdx.app;
                Object listener = app.getApplicationListener();
                if (listener == null) return;
                main = ArenaHost.controller(listener);
                if (main == null) return;
                host = new ArenaHost(main);
                removeSelectionListener = ArenaHost.watchSelection(main, this::resumeSelection);
            }
            tick();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // A hook failure must not leave a client in a half-started arena match.
            suspended = true;
            LOG.log(Level.WARNING, "Arena disabled after game hook error");
            try {
                detach();
                if (attempt != null) {
                    if (attempt.player != null && attempt.player.getState() == BMSPlayer.STATE_READY)
                        attempt.player.stopPlay();
                    api.command("dnf", ArenaCompat.map("round_id", attempt.round));
                }
                if (host != null) host.showFailure();
            } catch (RuntimeException | LinkageError cleanupError) {
                LOG.log(Level.WARNING, "Arena could not complete hook cleanup");
            }
        } finally {
            if (!suspended && !waitingForSelection && installed == this && Gdx.app != null)
                Gdx.app.postRunnable(this);
        }
    }

    private void tick() throws ReflectiveOperationException {
        MainState scene = main.getCurrentState();
        if (scene == null) return;
        // Solo play, quick retries and courses need no Arena work. On supported
        // hosts the next selector transition will restart the render hook.
        if (!(scene instanceof MusicSelector) && attempt == null && !inRoom) {
            hideOverlay();
            waitingForSelection = removeSelectionListener != null;
            return;
        }
        JsonValue room = api.snapshot();
        JsonValue self = room == null ? null : member(room, room.getString("self_id"));
        inRoom = self != null;
        if (attempt != null) tickAttempt(scene, room, self);
        if (!(scene instanceof MusicSelector) && folder != null && folder.charts.length > 0 &&
                (self == null || !folderRound.equals(room.getString("round_id"))))
            folder.charts = ArenaFolder.EMPTY;
        if (scene instanceof MusicSelector) {
            selectFrame((MusicSelector) scene, room, self);
        } else if (attempt == null) {
            hideOverlay();
        }
    }

    private void selectFrame(MusicSelector select, JsonValue room, JsonValue self) throws ReflectiveOperationException {
        if (select != selector) {
            bars = host.bars(select);
            selector = select;
            folder = new ArenaFolder();
            folderRound = folderSha = "";
            bars.append("arena.bridge", folder);
            if (bars.directory().size == 0) bars.refresh();
        }
        boolean ctrl = Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) || Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT);
        boolean join = ctrl && Gdx.input.isKeyPressed(Input.Keys.J);
        boolean leave = ctrl && Gdx.input.isKeyPressed(Input.Keys.L);
        boolean focus = bars.selected() == folder || insideArena();
        // J may also be mapped to a native selector action. A chord can move the
        // highlight during input at the end of the frame before we see its rising edge.
        boolean shortcutFocus = focus || previouslyFocused;
        previouslyFocused = focus;

        if (join && !wasJoin && shortcutFocus && self == null && !api.leaving()) {
            joiningGesture = true;
            api.command("join", ArenaCompat.map());
        }
        // A slow join may outlive the key press. Do not let native PLAY start
        // a solo chart while the server is still admitting this player.
        if (joiningGesture || api.joining()) {
            select.selectSong(null);
            if (!join && !api.joining()) joiningGesture = false;
        }
        if (leave && !wasLeave && self != null) {
            wasLeave = true;
            select.selectSong(null);
            api.command("leave", ArenaCompat.map());
            return;
        }
        wasJoin = join;
        wasLeave = leave;

        String round = room == null ? "" : room.getString("round_id");
        JsonValue chart = self == null ? null : room.get("chart");
        String sha = chart == null || chart.isNull() ? "" : chart.getString("sha256");
        if (!round.equals(folderRound) || !sha.equals(folderSha)) {
            folderRound = round;
            folderSha = sha;
            if (!sha.isEmpty()) select.selectSong(null);
            replaceChart(select, round, sha, chart);
        }
        focus = bars.selected() == folder || insideArena();
        if (room == null || self == null) {
            if (focus || System.nanoTime() < noticeUntil) {
                String info = api.leaving() ? "Leaving..." : api.joining() ? "Connecting..." : "Ctrl+J to join";
                display("lobby", statusText("Arena  " + info));
            } else hideOverlay();
            return;
        }
        String phase = room.getString("phase");
        boolean picking = "picking".equals(phase);
        String pickerId = room.getString("picker_id", "");
        boolean myTurn = self.getString("id").equals(pickerId);
        BMSPlayerMode requested = host.requestedPlay(select);
        if (requested != null) {
            // 0.8.8 input writes MusicSelector.play at the end of its frame. The next
            // MusicSelector.render consumes it and opens the chart.
            select.selectSong(null);
            Bar selectedBar = bars.selected();
            if (requested == BMSPlayerMode.PLAY && selectedBar instanceof SongBar && ((SongBar) selectedBar).existsSong()) {
                SongData selected = ((SongBar) selectedBar).getSongData();
                if (picking && myTurn && room.get("members").size >= 2) {
                    String title = selected.getFullTitle();
                    if (title == null || title.trim().isEmpty()) title = selected.getSha256();
                    if (System.nanoTime() - lastCommand > 700_000_000L) {
                        lastCommand = System.nanoTime();
                        api.command("pick", ArenaCompat.map("round_id", round, "sha256", selected.getSha256(),
                                "title", chartTitle(title)));
                    }
                } else if ("loading".equals(phase) && insideArena() && sha.equalsIgnoreCase(selected.getSha256())
                        && attempt == null && !self.getBoolean("finished")) {
                    attempt = new Attempt(round, sha);
                    select.selectSong(BMSPlayerMode.PLAY);
                }
            }
        }
        String info;
        if (picking && room.get("members").size < 2) info = "Waiting for another player";
        else if (picking && myTurn) info = "Your pick: confirm a local chart";
        else if (picking) {
            JsonValue picker = member(room, pickerId);
            info = "Picking: " + (picker == null ? "..." : picker.getString("name"));
        } else if (self.getBoolean("finished") || self.getBoolean("dnf")) info = "Waiting for results";
        else info = "Confirm the Arena chart";
        display("room-" + round + phase + pickerId, statusText("Arena  " + info + "\nCtrl+L to leave"));
    }

    private boolean insideArena() {
        com.badlogic.gdx.utils.Queue<?> directory = bars.directory();
        return directory.size > 0 && directory.last() == folder;
    }

    private void replaceChart(MusicSelector select, String round, String sha, JsonValue chart) {
        if (insideArena()) bars.close();
        folder.charts = ArenaFolder.EMPTY;
        if (sha.isEmpty()) return;
        for (SongData song : select.getSongDatabase().getSongDatas(new String[]{sha})) {
            if (sha.equalsIgnoreCase(song.getSha256()) && ArenaHost.hasChart(song.getPath())) {
                folder.charts = new Bar[]{new SongBar(song)};
                // Move each member directly to the published chart for confirmation.
                bars.open(null);
                bars.select(folder);
                bars.open(folder);
                bars.select(folder.charts[0]);
                return;
            }
        }
        notice("Missing local chart: " + chart.getString("title") + "  |  round cancelled");
        attempt = new Attempt(round, sha);
        attempt.terminal = "dnf";
    }

    private void tickAttempt(MainState scene, JsonValue room, JsonValue self) {
        Attempt a = attempt;
        boolean current = self != null && a.round.equals(room.getString("round_id"))
                && !self.getBoolean("finished") && !self.getBoolean("dnf");
        if (!current) {
            if (a.terminal == null && scene instanceof MusicDecide) {
                main.changeState(MainState.MainStateType.MUSICSELECT);
            } else if (scene instanceof BMSPlayer) {
                BMSPlayer p = (BMSPlayer) scene;
                if (p.getState() <= BMSPlayer.STATE_READY && (p == a.player || a.player == null
                        && a.sha.equalsIgnoreCase(main.getPlayerResource().getBMSModel().getSHA256()))) p.stopPlay();
            }
            attempt = null;
            hideOverlay();
            return;
        }
        if (a.terminal == null && !(scene instanceof MusicSelector)) a.leftSelector = true;
        if (a.terminal == null && scene instanceof BMSPlayer) {
            BMSPlayer player = (BMSPlayer) scene;
            if (a.player == null) {
                if (main.getPlayerResource().getPlayMode() != BMSPlayerMode.PLAY || main.getPlayerResource().getCourseBMSModels() != null
                        || !a.sha.equalsIgnoreCase(main.getPlayerResource().getBMSModel().getSHA256())) {
                    player.stopPlay();
                    a.terminal = "dnf";
                } else a.player = player;
            } else if (a.player != player) {
                a.terminal = "dnf"; // Native quick retry creates a different play state.
            }
            if (a.terminal == null) playFrame(player, room, self, a);
        } else if (a.terminal == null && scene instanceof MusicResult && a.player != null) {
            ScoreData score = main.getPlayerResource().getScoreData();
            if (score == null) a.terminal = "dnf";
            else {
                a.finalEx = score.getExscore();
                a.terminal = "finish";
                display("finish", "Arena  Final EX " + a.finalEx);
            }
        } else if (a.terminal == null && !(scene instanceof MusicDecide)
                && (!(scene instanceof MusicSelector) || a.leftSelector)) {
            a.terminal = "dnf";
        } else if (a.terminal == null && scene instanceof MusicSelector && !a.leftSelector) {
            // A normal accepted play request leaves the selector on the same frame.
            a.terminal = "dnf";
            notice("Could not open arena chart");
        }
        if (a.terminal != null && System.nanoTime() >= a.nextTerminal) {
            a.nextTerminal = System.nanoTime() + 1_000_000_000L;
            Map<String,Object> body = "finish".equals(a.terminal) ? ArenaCompat.map("round_id", a.round, "exscore", a.finalEx)
                    : ArenaCompat.map("round_id", a.round);
            api.command(a.terminal, body);
        }
    }

    private void playFrame(BMSPlayer player, JsonValue room, JsonValue self, Attempt a) {
        int state = player.getState();
        long now = System.nanoTime();
        if (state == BMSPlayer.STATE_READY) {
            JsonValue deadline = room.get("start_at_ms");
            boolean counting = deadline != null && !deadline.isNull();
            long remaining = counting ? a.remainingMs(now, deadline.asLong(), api) : Long.MAX_VALUE;
            if (api.snapshotAgeMs() > (counting ? 2000 : 8000)
                    || (a.startLocked && (!counting || remaining < -START_GRACE_MS || remaining > 10000))) {
                player.stopPlay();
                a.terminal = "dnf";
                notice("Arena start expired");
                return;
            }
            updateReadyTimer(main, ((PlaySkin) player.getSkin()).getPlaystart(), remaining);
            if (!self.getBoolean("ready") && now >= a.nextReady) {
                a.nextReady = now + 900_000_000L;
                api.command("ready", ArenaCompat.map("round_id", a.round, "sha256", a.sha));
            }
            int seconds = counting ? (int) ((Math.max(0, remaining) + 999) / 1000) : -1;
            if (seconds != a.shownSeconds) {
                a.shownSeconds = seconds;
                display("ready", counting ? "Arena  Start in " + seconds : "Arena  Waiting for all charts to load");
            }
        } else if (state == BMSPlayer.STATE_PLAY) {
            if (now < a.nextHud && now < a.nextScore) return;
            int ex = player.getJudgeManager().getScoreData().getExscore();
            if (now >= a.nextScore) {
                // The room acknowledges EX monotonically. A lost update is retried with
                // the latest value, even if there are no more notes before the result.
                a.nextScore = now + 350_000_000L;
                if (ex > self.getInt("exscore") && "playing".equals(room.getString("phase")))
                    api.command("score", ArenaCompat.map("round_id", a.round, "exscore", ex));
            }
            if (now < a.nextHud) return;
            a.nextHud = now + 180_000_000L;
            StringBuilder text = new StringBuilder("Arena  EX ").append(ex);
            for (JsonValue peer = room.get("members").child; peer != null; peer = peer.next) {
                if (peer.getString("id").equals(self.getString("id"))) continue;
                int diff = ex - peer.getInt("exscore");
                text.append("\n").append(peer.getString("name")).append("  ");
                if (peer.getBoolean("dnf")) text.append("DNF");
                else text.append(diff >= 0 ? "+" : "").append(diff);
            }
            display("live-" + a.round, text.toString());
        } else if (state == BMSPlayer.STATE_PRACTICE_FINISHED) {
            a.terminal = "dnf";
        }
    }

    static void updateReadyTimer(MainController timer, int skinPlayStartMs, long remainingMs) {
        // Native render checks strictly > playstart. Its own code starts the judge,
        // background audio and TIMER_PLAY together on the first eligible frame.
        if (remainingMs == Long.MAX_VALUE) {
            // An off timer reads as zero, which would satisfy a skin's negative delay.
            if (skinPlayStartMs < 0) timer.setMicroTimer(TIMER_READY, Long.MAX_VALUE / 2);
            else timer.setTimerOff(TIMER_READY);
            return;
        }
        long elapsedUs = System.nanoTime() / 1000L - timer.getStartMicroTime();
        long gateMs = Math.max(0L, remainingMs) - skinPlayStartMs - 1L;
        timer.setMicroTimer(TIMER_READY, elapsedUs + gateMs * 1000L);
    }

    static String chartTitle(String title) {
        // The server counts Unicode code points, not UTF-16 code units.
        if (title.length() <= 512 || title.codePointCount(0, title.length()) <= 512) return title;
        return title.substring(0, title.offsetByCodePoints(0, 512));
    }

    private static JsonValue member(JsonValue room, String id) {
        for (JsonValue m = room.get("members").child; m != null; m = m.next)
            if (m.getString("id").equals(id)) return m;
        return null;
    }

    private void notice(String message) {
        notice = message;
        noticeUntil = System.nanoTime() + 7_000_000_000L;
    }

    private String statusText(String info) {
        if (System.nanoTime() < noticeUntil) info += "\n" + notice;
        String error = api.error();
        if (error != null && !error.isEmpty()) info += "\n" + error;
        return info;
    }

    private void display(String key, String text) {
        host.display(key, text);
    }

    private void hideOverlay() {
        if (host != null) host.hide();
    }

}
