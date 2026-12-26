package arena;

import bms.player.beatoraja.BMSPlayerMode;
import bms.player.beatoraja.MainController;
import bms.player.beatoraja.MainStateListener;
import bms.player.beatoraja.MessageRenderer;
import bms.player.beatoraja.select.MusicSelector;
import bms.player.beatoraja.select.bar.Bar;
import bms.player.beatoraja.select.bar.DirectoryBar;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.Queue;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.BiFunction;

/** Resolve the different in-process selector and message APIs once, on the render thread. */
final class ArenaHost {
    // A host adapter may supply a high-contrast native message on the render thread.
    static BiFunction<MessageRenderer, String, MessageRenderer.Message> customMessage;
    private final Field pendingPlay;
    private final Method getBars;
    private final Overlay overlay;

    static MainController controller(Object listener) throws ReflectiveOperationException {
        if (listener instanceof MainController) return (MainController) listener;
        // Both LWJGL launchers capture the controller in an anonymous ApplicationListener.
        // The compiler-generated field name can change across forks.
        Field capture = null;
        for (Class<?> type = listener.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && MainController.class.isAssignableFrom(field.getType())) {
                    if (capture != null) throw new NoSuchFieldException("Multiple MainController fields on " + listener.getClass());
                    capture = field;
                }
            }
        }
        if (capture == null) throw new NoSuchFieldException("No MainController on " + listener.getClass());
        capture.setAccessible(true);
        return (MainController) capture.get(listener);
    }

    ArenaHost(MainController main) throws ReflectiveOperationException {
        pendingPlay = MusicSelector.class.getDeclaredField("play");
        if (pendingPlay.getType() != BMSPlayerMode.class) throw new NoSuchFieldException("MusicSelector.play has an unsupported type");
        pendingPlay.setAccessible(true);
        Method barAccessor;
        try {
            barAccessor = MusicSelector.class.getMethod("getBarManager");
        } catch (NoSuchMethodException olderSelector) {
            barAccessor = MusicSelector.class.getMethod("getBarRender");
        }
        getBars = barAccessor;
        Overlay renderer;
        try {
            Method accessor = MainController.class.getMethod("getMessageRenderer");
            renderer = new NativeOverlay(main, accessor);
        } catch (NoSuchMethodException withoutMessages) {
            renderer = new ImGuiOverlay();
        }
        overlay = renderer;
    }

    BMSPlayerMode requestedPlay(MusicSelector selector) throws IllegalAccessException {
        return (BMSPlayerMode) pendingPlay.get(selector);
    }

    static boolean hasChart(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            Path file = Paths.get(path);
            if (Files.isRegularFile(file)) return true;
            // 0.8.9 indexes archive entries as virtual paths such as set.zip!/song.bms.
            // Resolve only when publishing a chart. Earlier releases lack this API.
            if (path.indexOf('!') < 0) return false;
            Class<?> resources = Class.forName("bms.player.beatoraja.song.SongResources");
            Method fromPath = resources.getMethod("fromPath", Path.class);
            return Boolean.TRUE.equals(fromPath.getReturnType().getMethod("exists").invoke(fromPath.invoke(null, file)));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** Some older forks have no scene callbacks. They can still check the scene on each frame. */
    static Runnable watchSelection(MainController main, Runnable wake) {
        try {
            Field field = MainController.class.getDeclaredField("stateListener");
            field.setAccessible(true);
            Object listeners = field.get(main);
            if (listeners instanceof Array) return SelectionListener.add((Array<?>) listeners, wake);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Keep support for hosts with a different listener ABI.
        }
        return null;
    }

    // Isolate the optional host interface so Arena can load even when it is absent.
    private static final class SelectionListener {
        @SuppressWarnings("unchecked")
        static Runnable add(Array<?> entries, Runnable wake) {
            Array<MainStateListener> listeners = (Array<MainStateListener>) entries;
            MainStateListener listener = (scene, event) -> {
                if (scene instanceof MusicSelector) wake.run();
            };
            listeners.add(listener);
            return () -> listeners.removeValue(listener, true);
        }
    }

    Bars bars(MusicSelector selector) throws ReflectiveOperationException {
        return new Bars(invoke(getBars, selector), getBars.getReturnType());
    }

    /** Older selectors put these operations on BarRenderer. Newer ones expose BarManager. */
    static final class Bars {
        private final Object target;
        private final Method append, refresh, open, selected, select, directory, close;

        Bars(Object target, Class<?> type) throws ReflectiveOperationException {
            this.target = target;
            append = type.getMethod("setAppendDirectoryBar", String.class, Bar.class);
            refresh = type.getMethod("updateBar");
            selected = type.getMethod("getSelected");
            select = type.getMethod("setSelected", Bar.class);
            directory = type.getMethod("getDirectory");
            close = type.getMethod("close");
            Method update;
            try {
                update = type.getMethod("updateBar", DirectoryBar.class);
            } catch (NoSuchMethodException generalBar) {
                update = type.getMethod("updateBar", Bar.class);
            }
            open = update;
        }

        void append(String key, Bar folder) { invoke(append, target, key, folder); }
        void refresh() { invoke(refresh, target); }
        void open(DirectoryBar folder) { invoke(open, target, folder); }
        Bar selected() { return (Bar) invoke(selected, target); }
        void select(Bar bar) { invoke(select, target, bar); }
        Queue<?> directory() { return (Queue<?>) invoke(directory, target); }
        void close() { invoke(close, target); }
    }

    void display(String key, String text) { overlay.display(key, text); }
    void hide() { overlay.hide(); }
    void showFailure() { overlay.failure(); }

    private interface Overlay {
        void display(String key, String text);
        void hide();
        void failure();
    }

    private static final class NativeOverlay implements Overlay {
        private final MainController main;
        private final Method accessor;
        private MessageRenderer.Message message;
        private String messageKey = "";
        private String glyphs = "";
        private String previous;

        NativeOverlay(MainController main, Method accessor) {
            this.main = main;
            this.accessor = accessor;
        }

        private MessageRenderer renderer() { return (MessageRenderer) invoke(accessor, main); }

        @Override public void display(String key, String text) {
            if (message != null && key.equals(messageKey) && text.equals(previous)) return;
            // Message.setText reuses the atlas generated for the initial string.
            if (message == null || (customMessage == null && !key.equals(messageKey))
                    || text.codePoints().anyMatch(c -> c > 127 && glyphs.indexOf(c) < 0)) {
                hide();
                MessageRenderer renderer = renderer();
                if (renderer == null) return;
                message = customMessage == null ? renderer.addMessage(text, Color.CYAN, 0)
                        : customMessage.apply(renderer, text);
                glyphs = text;
            }
            message.setText(text);
            messageKey = key;
            previous = text;
        }

        @Override public void hide() {
            if (message != null) message.stop();
            message = null;
            previous = null;
        }

        @Override public void failure() {
            MessageRenderer renderer = renderer();
            if (renderer != null) renderer.addMessage("Arena disabled: see game log", 12000, Color.ORANGE, 0);
        }
    }

    /** Endless Dream draws these notifications during its native ImGui pass in every scene. */
    private static final class ImGuiOverlay implements Overlay {
        private final Constructor<?> newToast;
        private final Method insert;
        private final Method setText;
        private final Method setTitle;
        private final List<?> notifications;
        private final Object info;
        private Object toast;
        private String previous;

        ImGuiOverlay() throws ReflectiveOperationException {
            ClassLoader loader = MainController.class.getClassLoader();
            String name = "bms.player.beatoraja.modmenu.ImGuiNotify";
            Class<?> api = Class.forName(name, false, loader);
            Class<?> item = Class.forName(name + "$Toast", false, loader);
            Class<?> type = Class.forName(name + "$ToastType", false, loader);
            info = type.getField("Info").get(null);
            newToast = item.getConstructor(type, int.class, String.class);
            insert = api.getMethod("insertNotification", item);
            setText = item.getMethod("setContent", String.class);
            setTitle = item.getMethod("setTitle", String.class);
            // removeNotification(int) indexes a global list. Retain and remove our own toast by identity.
            Field items = api.getDeclaredField("notifications");
            items.setAccessible(true);
            notifications = (List<?>) items.get(null);
        }

        private Object create(String text, int duration) {
            try {
                Object item = newToast.newInstance(info, duration, text);
                invoke(setTitle, item, "Arena");
                invoke(insert, null, item);
                return item;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Could not create Arena notification", e);
            }
        }

        @Override public void display(String key, String text) {
            if (toast == null) toast = create(text, Integer.MAX_VALUE / 2);
            else if (!text.equals(previous)) invoke(setText, toast, text);
            previous = text;
        }

        @Override public void hide() {
            if (toast != null) notifications.remove(toast);
            toast = null;
            previous = null;
        }

        @Override public void failure() { create("Arena disabled: see game log", 12000); }
    }

    private static Object invoke(Method method, Object target, Object... args) {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException(method.toString(), e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(method.toString(), e);
        }
    }
}
