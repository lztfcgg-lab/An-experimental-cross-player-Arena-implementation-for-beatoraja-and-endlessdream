package arena;

import bms.player.beatoraja.MainState;
import bms.player.beatoraja.MessageRenderer;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.GlyphLayout;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator;
import com.badlogic.gdx.utils.Array;
import java.lang.reflect.Field;

/** An Arena-only panel in the normal 0.8.9 message pass, after the skin has drawn. */
final class ArenaNotice extends MessageRenderer.Message {
    private final GlyphLayout layout = new GlyphLayout();
    private final Color savedColor = new Color();
    private final int width;
    private BitmapFont font;
    private Texture pixel;
    private String previous;

    private ArenaNotice(int width) {
        super("", 24 * 60 * 60 * 1000, Color.WHITE, 0);
        this.width = width;
    }

    @SuppressWarnings("unchecked")
    static MessageRenderer.Message add(MessageRenderer renderer, String text, int width) {
        ArenaNotice notice = new ArenaNotice(width);
        try {
            Field generator = MessageRenderer.class.getDeclaredField("generator");
            Field queue = MessageRenderer.class.getDeclaredField("messages");
            generator.setAccessible(true);
            queue.setAccessible(true);
            var atlas = (FreeTypeFontGenerator) generator.get(renderer);
            var messages = (Array<MessageRenderer.Message>) queue.get(renderer);
            var params = new FreeTypeFontGenerator.FreeTypeFontParameter();
            params.size = Math.max(16, Math.min(24, width / 40));
            params.characters += text;
            notice.font = atlas.generateFont(params);
            Pixmap white = new Pixmap(1, 1, Pixmap.Format.RGBA8888);
            try {
                white.setColor(Color.WHITE);
                white.fill();
                notice.pixel = new Texture(white);
            } finally {
                white.dispose();
            }
            notice.setText(text);
            // The renderer walks backwards and reserves one line per native notice.
            // Put the multiline Arena panel below all of them, including the login notice.
            messages.insert(0, notice);
            return notice;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            notice.dispose();
            ArenaHost.customMessage = null;
            return renderer.addMessage(text, Color.CYAN, 0);
        }
    }

    @Override public void setText(String text) {
        if (text.equals(previous)) return;
        previous = text;
        font.getData().setScale(1);
        layout.setText(font, text);
        if (layout.width > width - 44) {
            font.getData().setScale((width - 44f) / layout.width);
            layout.setText(font, text);
        }
    }

    @Override public void draw(MainState state, SpriteBatch batch, int x, int y) {
        float left = Math.min(x, width - layout.width - 32);
        float top = y - 6;
        float h = layout.height + 16;
        savedColor.set(batch.getColor());
        batch.setColor(.03f, .06f, .10f, .93f);
        batch.draw(pixel, left, top - h, layout.width + 24, h);
        batch.setColor(.09f, .9f, .83f, 1);
        batch.draw(pixel, left, top - h, 3, h);
        batch.setColor(savedColor);
        font.draw(batch, layout, left + 12, top - 8);
    }

    @Override public void dispose() {
        if (font != null) font.dispose();
        if (pixel != null) pixel.dispose();
    }
}
