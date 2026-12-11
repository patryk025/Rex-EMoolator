package pl.genschu.bloomooemulator.engine.render;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.utils.Disposable;
import pl.genschu.bloomooemulator.engine.context.EngineVariable;
import pl.genschu.bloomooemulator.engine.context.GameContext;
import pl.genschu.bloomooemulator.engine.filters.Filter;
import pl.genschu.bloomooemulator.interpreter.variable.AnimoVariable;
import pl.genschu.bloomooemulator.interpreter.variable.FontVariable;
import pl.genschu.bloomooemulator.interpreter.variable.ImageVariable;
import pl.genschu.bloomooemulator.interpreter.variable.PatternVariable;
import pl.genschu.bloomooemulator.engine.context.CurrentImageProvider;
import pl.genschu.bloomooemulator.interpreter.variable.TextVariable;
import pl.genschu.bloomooemulator.interpreter.variable.Variable;
import pl.genschu.bloomooemulator.objects.Image;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasCoordinateSystem;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasRect;
import pl.genschu.bloomooemulator.geometry.coordinates.OpenGlRect;

import java.util.Optional;

/**
 * Class responsible for rendering graphics.
 */
public class GraphicsRenderer implements Disposable {
    private final SpriteBatch batch;

    public GraphicsRenderer(SpriteBatch batch) {
        this.batch = batch;
    }

    /**
     * Renders an object of type ImageVariable.
     */
    public void renderImage(ImageVariable imageVariable) {
        if (!imageVariable.isVisible()) {
            return;
        }

        Image image = imageVariable.getImage();
        if (image == null || image.getImageTexture() == null) {
            return;
        }

        CanvasRect rect = imageVariable.getRect();
        OpenGlRect destination = imageDestination(rect);
        batch.setColor(1, 1, 1, imageVariable.getOpacity());
        if (imageVariable.hasFilters()) {
            // get first filter (not sure if there can be more at once)
            Filter filter = imageVariable.getFilters().get(0);
            filter.apply(batch, image.getImageTexture(), destination);
        } else {
            batch.draw(image.getImageTexture(),
                    asFloat(destination.x()), asFloat(destination.y()),
                    asFloat(destination.width()), asFloat(destination.height()));
        }
    }

    /**
     * Renders an object of type AnimoVariable.
     */
    public void renderAnimo(AnimoVariable animoVariable) {
        if (!animoVariable.isVisible()) {
            return;
        }

        if(!animoVariable.isRenderedOnCanvas()) {
            return;
        }

        Image image = animoVariable.getCurrentImage();
        if (image == null || image.getImageTexture() == null) {
            return;
        }

        CanvasRect rect = animoVariable.getRect();
        OpenGlRect destination = imageDestination(rect);
        batch.setColor(1, 1, 1, animoVariable.getCalculatedOpacity());

        if (animoVariable.hasFilters()) {
            // get first filter (not sure if there can be more at once)
            Filter filter = animoVariable.getFilters().get(0);
            filter.apply(batch, image.getImageTexture(), destination);
        } else {
            batch.draw(image.getImageTexture(),
                    asFloat(destination.x()), asFloat(destination.y()),
                    asFloat(destination.width()), asFloat(destination.height()));
        }
    }

    /**
     * Renders one PATTERN tile. The board decides where it goes, and the graphic only
     * has to be visible: TOCANVAS is about the screen list, which a tile does not need.
     */
    public void renderPatternTile(PatternVariable.Tile tile, CanvasRect bounds) {
        Image image = tile.graphic instanceof CurrentImageProvider provider
                ? provider.getCurrentImage()
                : null;
        if (image == null || image.getImageTexture() == null) {
            return;
        }

        java.util.List<Filter> filters = java.util.List.of();
        float opacity = 1f;
        if (tile.graphic instanceof ImageVariable graphic) {
            filters = graphic.getFilters();
            opacity = graphic.getOpacity();
        } else if (tile.graphic instanceof AnimoVariable graphic) {
            filters = graphic.getFilters();
            opacity = graphic.getCalculatedOpacity();
        }

        OpenGlRect destination = imageDestination(bounds);
        batch.setColor(1, 1, 1, opacity);
        if (!filters.isEmpty()) {
            filters.get(0).apply(batch, image.getImageTexture(), destination);
        } else {
            batch.draw(image.getImageTexture(),
                    asFloat(destination.x()), asFloat(destination.y()),
                    asFloat(destination.width()), asFloat(destination.height()));
        }
    }

    static OpenGlRect imageDestination(CanvasRect rect) {
        return CanvasCoordinateSystem.toOpenGl(rect);
    }

    static float asFloat(double value) {
        return (float) value;
    }

    @Override
    public void dispose() {
        // Zwolnienie zasobów, jeśli są potrzebne
    }
}

/** Applies clipping in fixed FBO pixels, bypassing backbuffer/HiDPI scaling. */
final class LogicalScissor {
    private LogicalScissor() {}

    static boolean enable(SpriteBatch batch, CanvasRect rect) {
        OpenGlRect scissor = scissorRect(rect).orElse(null);
        if (scissor == null) {
            return false;
        }

        batch.flush();
        Gdx.gl.glEnable(GL20.GL_SCISSOR_TEST);
        Gdx.gl.glScissor(
                (int) scissor.x(),
                (int) scissor.y(),
                (int) scissor.width(),
                (int) scissor.height());
        return true;
    }

    static Optional<OpenGlRect> scissorRect(CanvasRect rect) {
        return rect.intersection(CanvasCoordinateSystem.BOUNDS)
                .map(CanvasCoordinateSystem::toOpenGl);
    }

    static void disable(SpriteBatch batch) {
        batch.flush();
        Gdx.gl.glDisable(GL20.GL_SCISSOR_TEST);
    }
}

/**
 * Class responsible for rendering text.
 */
class TextRenderer implements Disposable {
    private final SpriteBatch batch;
    private final BitmapFont defaultFont;

    public TextRenderer(SpriteBatch batch) {
        this.batch = batch;
        this.defaultFont = new BitmapFont();
    }

    /**
     * Renders a TextVariable using its script-selected Piklib FONT.
     */
    public void renderText(TextVariable textVariable, GameContext context) {
        if (!textVariable.isVisible()) {
            return;
        }

        String text = textVariable.getText();
        if (text == null || text.isEmpty()) return;

        CanvasRect rect = textVariable.getRect();
        if (rect == null) return;

        EngineVariable selectedFont = textVariable.getFontName() == null
                ? null
                : context.getVariable(textVariable.getFontName());
        if (selectedFont instanceof FontVariable font && font.isLoaded()) {
            renderPiklibText(textVariable, font, rect);
            return;
        }

        renderFallbackText(text, rect);
    }

    private void renderPiklibText(TextVariable textVariable, FontVariable font, CanvasRect rect) {
        PiklibTextLayout.Layout layout = PiklibTextLayout.layout(
                font,
                textVariable.getText(),
                textVariable.getColor(),
                rect,
                textVariable.getHJustify(),
                textVariable.getVJustify()
        );

        boolean clippingPushed = false;
        if (rect.width() > 0 && rect.height() > 0) {
            clippingPushed = LogicalScissor.enable(batch, rect);
            if (!clippingPushed) {
                return;
            }
        }

        batch.setColor(1, 1, 1, 1);
        try {
            int activeColor = -1;
            for (PiklibTextLayout.Line line : layout.lines()) {
                for (PiklibTextLayout.GlyphPlacement glyph : line.glyphs()) {
                    TextureRegion region = font.getCharTexture(glyph.character());
                    if (region == null || region.getRegionWidth() <= 0) {
                        continue;
                    }
                    if (activeColor != glyph.color()) {
                        activeColor = glyph.color();
                        batch.setColor(
                                ((activeColor >>> 16) & 0xFF) / 255f,
                                ((activeColor >>> 8) & 0xFF) / 255f,
                                (activeColor & 0xFF) / 255f,
                                1f
                        );
                    }
                    CanvasRect glyphBounds = CanvasRect.fromPositionAndSize(
                            glyph.x(), glyph.top(),
                            region.getRegionWidth(), font.getCharHeight());
                    OpenGlRect destination = CanvasCoordinateSystem.toOpenGl(glyphBounds);
                    batch.draw(region,
                            GraphicsRenderer.asFloat(destination.x()),
                            GraphicsRenderer.asFloat(destination.y()));
                }
            }
        } finally {
            if (clippingPushed) {
                LogicalScissor.disable(batch);
            }
            batch.setColor(1, 1, 1, 1);
        }
    }

    private void renderFallbackText(String text, CanvasRect rect) {
        float startX = rect.left();
        float startY = GraphicsRenderer.asFloat(
                CanvasCoordinateSystem.toOpenGlY(rect.top()));

        String[] lines = text.replace("\n", "").replace('\r', '|').split("\\|", -1);
        float lineHeight = defaultFont.getLineHeight();

        for (int i = 0; i < lines.length; i++) {
            defaultFont.draw(batch, lines[i], startX, startY - (i * lineHeight));
        }
    }

    @Override
    public void dispose() {
        defaultFont.dispose();
    }
}

/**
 * Class responsible for rendering masks.
 */
class MaskRenderer implements Disposable {
    private final SpriteBatch batch;

    public MaskRenderer(SpriteBatch batch) {
        this.batch = batch;
    }

    /**
     * Renders a clipping mask for the graphic object.
     */
    public void renderWithClipping(Image image, CanvasRect rect, CanvasRect clippingRect) {
        if (clippingRect == null) {
            return;
        }

        if (!LogicalScissor.enable(batch, clippingRect)) {
            return;
        }
        try {
            OpenGlRect destination = GraphicsRenderer.imageDestination(rect);
            batch.draw(image.getImageTexture(),
                    GraphicsRenderer.asFloat(destination.x()),
                    GraphicsRenderer.asFloat(destination.y()),
                    GraphicsRenderer.asFloat(destination.width()),
                    GraphicsRenderer.asFloat(destination.height()));
        } finally {
            LogicalScissor.disable(batch);
        }
    }

    @Override
    public void dispose() {
        //
    }
}

/**
 * Class responsible for rendering alpha masks.
 */
class AlphaMaskRenderer implements Disposable {
    private final SpriteBatch batch;

    public AlphaMaskRenderer(SpriteBatch batch) {
        this.batch = batch;
    }

    /**
     * Renders an image whose alpha was merged with a mask by MERGEALPHA.
     *
     * <p>BlooMoo overwrites the image's alpha with the mask's inside the mask's area and keeps
     * the image's own alpha elsewhere; opacity applies on top. We rebuild that alpha in the
     * destination alpha channel (a scratch channel: the canvas is presented without blending)
     * and then draw the colors weighted by it.
     */
    public void renderWithAlphaMask(ImageVariable imageVariable, CanvasRect rect,
                                    CanvasRect clippingRect,
                                    ImageVariable.AlphaMaskBinding alphaMask) {
        Image image = imageVariable.getImage();
        if (image == null || image.getImageTexture() == null) {
            return;
        }

        float opacity = imageVariable.getOpacity();
        Image maskImage = alphaMask.mask().getImage();
        if (maskImage == null || maskImage.getImageTexture() == null) {
            batch.setColor(1, 1, 1, opacity);
            draw(image.getImageTexture(), rect, clippingRect);
            batch.setColor(1, 1, 1, 1);
            return;
        }

        batch.flush();
        try {
            // Destination alpha = the image's own alpha times its opacity.
            Gdx.gl.glColorMask(false, false, false, true);
            batch.setBlendFunction(GL20.GL_ONE, GL20.GL_ZERO);
            batch.setColor(1, 1, 1, opacity);
            draw(image.getImageTexture(), rect, null);

            // Inside the part of the mask that lies on the image, the mask's alpha replaces it.
            CanvasRect maskRect = alphaMask.boundsFor(rect, maskImage);
            CanvasRect maskOnImage = rect.intersection(maskRect).orElse(null);
            if (maskOnImage != null) {
                drawClipped(maskImage.getImageTexture(), maskRect, maskOnImage);
            }
            batch.flush();

            // Draw the colors weighted by the destination alpha built above.
            Gdx.gl.glColorMask(true, true, true, true);
            batch.setBlendFunction(GL20.GL_DST_ALPHA, GL20.GL_ONE_MINUS_DST_ALPHA);
            batch.setColor(1, 1, 1, 1);
            draw(image.getImageTexture(), rect, clippingRect);
            batch.flush();
        } finally {
            Gdx.gl.glColorMask(true, true, true, true);
            batch.setBlendFunction(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA);
            batch.setColor(1, 1, 1, 1);
        }
    }

    private void draw(Texture texture, CanvasRect rect, CanvasRect clippingRect) {
        if (clippingRect != null) {
            drawClipped(texture, rect, clippingRect);
            return;
        }
        OpenGlRect destination = GraphicsRenderer.imageDestination(rect);
        batch.draw(texture,
                GraphicsRenderer.asFloat(destination.x()),
                GraphicsRenderer.asFloat(destination.y()),
                GraphicsRenderer.asFloat(destination.width()),
                GraphicsRenderer.asFloat(destination.height()));
    }

    private void drawClipped(Texture texture, CanvasRect rect, CanvasRect clippingRect) {
        if (!LogicalScissor.enable(batch, clippingRect)) {
            return;
        }
        try {
            OpenGlRect destination = GraphicsRenderer.imageDestination(rect);
            batch.draw(texture,
                    GraphicsRenderer.asFloat(destination.x()),
                    GraphicsRenderer.asFloat(destination.y()),
                    GraphicsRenderer.asFloat(destination.width()),
                    GraphicsRenderer.asFloat(destination.height()));
        } finally {
            LogicalScissor.disable(batch);
        }
    }

    @Override
    public void dispose() {
    }
}
