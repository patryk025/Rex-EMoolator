package pl.genschu.bloomooemulator.interpreter.variable;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.TextureData;
import pl.genschu.bloomooemulator.annotations.InternalMutable;
import pl.genschu.bloomooemulator.engine.context.CanvasBoundsProvider;
import pl.genschu.bloomooemulator.engine.context.CurrentImageProvider;
import pl.genschu.bloomooemulator.engine.filters.Filter;
import pl.genschu.bloomooemulator.engine.render.RenderOrder;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasRect;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.helpers.ArgumentHelper;
import pl.genschu.bloomooemulator.interpreter.values.*;
import pl.genschu.bloomooemulator.interpreter.variable.capabilities.Initializable;
import pl.genschu.bloomooemulator.loader.ImageLoader;
import pl.genschu.bloomooemulator.objects.Image;
import pl.genschu.bloomooemulator.utils.FileUtils;

import java.util.*;

/**
 * ImageVariable represents a static image in the game.
 * Uses mutable ImageState for position, visibility, and loaded texture.
 */
public record ImageVariable(
    String name,
    @InternalMutable ImageState state,
    Map<String, SignalHandler> signals
) implements Variable, Initializable, CanvasBoundsProvider, CurrentImageProvider {

    /**
     * Mutable state for image rendering and collision.
     */
    public static final class ImageState {
        public Image image;
        public int posX = 0;
        public int posY = 0;
        public int anchorX = 0;
        public int anchorY = 0;
        public float opacity = 1f;
        public float pendingOpacity = 1f;
        public boolean redrawPending = false;
        public CanvasRect rect = new CanvasRect(0, 0, 0, 0);
        public CanvasRect clippingRect = null;
        public int priority = 0;
        public long renderOrder = RenderOrder.next();
        public boolean visible = true;
        public boolean monitorCollision = false;
        public boolean monitorCollisionAlpha = false;
        public String filename = "";
        public AlphaMaskBinding alphaMask = null;
        public final List<Filter> filters = new ArrayList<>();

        public ImageState() {}

        public ImageState copy() {
            ImageState copy = new ImageState();
            copy.image = this.image;
            copy.posX = this.posX;
            copy.posY = this.posY;
            copy.anchorX = this.anchorX;
            copy.anchorY = this.anchorY;
            copy.opacity = this.opacity;
            copy.pendingOpacity = this.pendingOpacity;
            copy.redrawPending = this.redrawPending;
            copy.rect = this.rect;
            copy.clippingRect = this.clippingRect;
            copy.priority = this.priority;
            copy.renderOrder = RenderOrder.next();
            copy.visible = this.visible;
            copy.monitorCollision = this.monitorCollision;
            copy.monitorCollisionAlpha = this.monitorCollisionAlpha;
            copy.filename = this.filename;
            copy.alphaMask = this.alphaMask;
            copy.filters.addAll(this.filters);
            return copy;
        }

        public void updateRect() {
            if (image == null) return;
            rect = CanvasRect.fromPositionAndSize(posX, posY, image.width, image.height);
        }

        public void dispose() {
            if (image != null && image.isLoaded() && image.getImageTexture() != null) {
                image.getImageTexture().dispose();
            }
        }
    }

    public ImageVariable {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Variable name cannot be null or empty");
        }
        if (state == null) {
            state = new ImageState();
        }
        if (signals == null) {
            signals = Map.of();
        } else {
            signals = Map.copyOf(signals);
        }
    }

    public ImageVariable(String name) {
        this(name, new ImageState(), Map.of());
    }

    public ImageVariable(String name, String filename) {
        this(name);
        state.filename = filename != null ? filename : "";
    }

    // ========================================
    // INTERFACE IMPLEMENTATION
    // ========================================

    @Override
    public Value value() {
        return NullValue.INSTANCE;
    }

    @Override
    public VariableType type() {
        return VariableType.IMAGE;
    }

    @Override
    public Variable withValue(Value newValue) {
        return this;
    }

    @Override
    public Map<String, MethodSpec> methods() {
        return METHODS;
    }

    @Override
    public Variable withSignal(String signalName, SignalHandler handler) {
        Map<String, SignalHandler> newSignals = new HashMap<>(signals);
        if (handler != null) {
            newSignals.put(signalName, handler);
        } else {
            newSignals.remove(signalName);
        }
        return new ImageVariable(name, state, newSignals);
    }

    @Override
    public Variable copyAs(String newName) {
        return new ImageVariable(newName, state.copy(), new HashMap<>(signals));
    }

    // ========================================
    // INITIALIZABLE
    // ========================================

    @Override
    public void init(Context context) {
        // Read attributes from context
        String filename = context.attributes().get(name, "FILENAME");
        if (filename != null) {
            state.filename = filename;
        }

        String visibleAttr = context.attributes().get(name, "VISIBLE");
        if (visibleAttr != null) {
            state.visible = visibleAttr.equalsIgnoreCase("TRUE");
        }

        String priorityAttr = context.attributes().get(name, "PRIORITY");
        if (priorityAttr != null) {
            try { state.priority = Integer.parseInt(priorityAttr); } catch (NumberFormatException ignored) {}
        }

        String monitorAttr = context.attributes().get(name, "MONITORCOLLISION");
        if (monitorAttr != null) {
            state.monitorCollision = monitorAttr.equalsIgnoreCase("TRUE");
        }

        String monitorAlphaAttr = context.attributes().get(name, "MONITORCOLLISIONALPHA");
        if (monitorAlphaAttr != null) {
            state.monitorCollisionAlpha = monitorAlphaAttr.equalsIgnoreCase("TRUE");
        }

        // Load image
        if (!state.filename.isEmpty()) {
            loadImage(context);
        }
    }

    public void load(pl.genschu.bloomooemulator.engine.Game game) {
        loadFromVfs(game);
    }

    private void loadImage(Context context) {
        loadFromVfs(context.getGame());
    }

    private void loadFromVfs(pl.genschu.bloomooemulator.engine.Game game) {
        String filename = state.filename;
        if (!filename.toUpperCase().endsWith(".IMG")) {
            filename = filename + ".IMG";
            state.filename = filename;
        }
        String vfsPath = FileUtils.resolveVfsPath(game, filename);
        try (java.io.InputStream is = game.getVfs().openRead(vfsPath)) {
            ImageLoader.loadImage(this, is);
            state.updateRect();
        } catch (Exception e) {
            Gdx.app.error("ImageVariable", "Error loading IMAGE: " + filename, e);
        }
    }

    // ========================================
    // CONVENIENT ACCESSORS (for managers)
    // ========================================

    public Image getImage() { return state.image; }
    public int getPosX() { return state.posX; }
    public int getPosY() { return state.posY; }
    public int getPriority() { return state.priority; }
    public float getOpacity() { return state.opacity; }
    public CanvasRect getRect() { return state.rect; }
    public CanvasRect getClippingRect() { return state.clippingRect; }
    @Override public CanvasRect getCanvasBounds() { return state.rect; }
    @Override public Image getCurrentImage() { return state.image; }
    public boolean isVisible() { return state.visible; }
    public long getRenderOrder() { return state.renderOrder; }
    public List<Filter> getFilters() { return state.filters; }
    public boolean hasFilters() { return !state.filters.isEmpty(); }
    public void addFilter(Filter filter) { state.filters.add(filter); }
    public void removeFilter(Filter filter) { state.filters.remove(filter); }
    public AlphaMaskBinding getAlphaMask() { return state.alphaMask; }

    public void moveBy(int dx, int dy, pl.genschu.bloomooemulator.engine.Game game) {
        state.posX += dx;
        state.posY += dy;
        state.updateRect();
        invalidate();
        if (game != null) game.markCollisionDirty(this);
    }

    public void setPriority(int priority) {
        state.priority = priority;
        state.renderOrder = RenderOrder.next();
    }

    /** MERGEALPHA state: the mask and where its top-left corner lies, in the image's own pixels. */
    public record AlphaMaskBinding(ImageVariable mask, int offsetX, int offsetY) {
        /** Canvas area the mask covers while the image is drawn at {@code imageRect}. */
        public CanvasRect boundsFor(CanvasRect imageRect, Image maskImage) {
            return CanvasRect.fromPositionAndSize(
                    imageRect.left() + offsetX, imageRect.top() + offsetY,
                    maskImage.width, maskImage.height);
        }
    }

    public boolean isAt(int x, int y) {
        return state.rect.contains(x, y);
    }

    public int getAlpha(int x, int y) {
        if (state.image == null || state.image.getImageTexture() == null) return 0;
        if (x < 0 || y < 0 || x >= state.image.width || y >= state.image.height) return 0;
        TextureData textureData = state.image.getImageTexture().getTextureData();
        if (!textureData.isPrepared()) textureData.prepare();
        Pixmap pixmap = textureData.consumePixmap();
        Color color = new Color(pixmap.getPixel(x, y));
        return (int) (color.a * 255f);
    }

    private void setPendingOpacity(int opacity) {
        state.pendingOpacity = Math.clamp(opacity, 0, 255) / 255.0f;
    }

    /**
     * Marks the image's area for redraw. SETOPACITY only stores the value: the screen shows it
     * once the area is redrawn. Besides INVALIDATE that happens on SETPOSITION, MOVE, SHOW and
     * HIDE, and when the whole canvas is redrawn (CANVASOBSERVER SETBKGPOS, REFRESH, ...).
     * The redraw itself comes with the next frame, so a SETOPACITY issued later in the same frame is
     * still picked up by {@link #commitPendingRedraw()}.
     */
    public void invalidate() {
        state.opacity = state.pendingOpacity;
        state.redrawPending = true;
    }

    /** Called by the renderer when it draws the image: applies what an earlier invalidation exposed. */
    public void commitPendingRedraw() {
        if (state.redrawPending) {
            state.opacity = state.pendingOpacity;
            state.redrawPending = false;
        }
    }

    // ========================================
    // METHODS DEFINITION
    // ========================================

    private static final Map<String, MethodSpec> METHODS = Map.ofEntries(
        Map.entry("GETALPHA", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int posX = ArgumentHelper.getInt(args.get(0));
            int posY = ArgumentHelper.getInt(args.get(1));
            int localX = posX - img.state.posX;
            int localY = posY - img.state.posY;
            int alpha = img.getAlpha(localX, localY);
            return MethodResult.returns(new IntValue(alpha));
        })),

        Map.entry("GETCENTERX", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int cx = (img.state.rect.left() + img.state.rect.right()) / 2;
            return MethodResult.returns(new IntValue(cx));
        })),

        Map.entry("GETCENTERY", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int cy = (img.state.rect.top() + img.state.rect.bottom()) / 2;
            return MethodResult.returns(new IntValue(cy));
        })),

        Map.entry("GETHEIGHT", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int h = img.state.image != null ? img.state.image.height : 0;
            return MethodResult.returns(new IntValue(h));
        })),

        Map.entry("GETPIXEL", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int posX = ArgumentHelper.getInt(args.get(0));
            int posY = ArgumentHelper.getInt(args.get(1));
            if (img.state.image == null || img.state.image.getImageTexture() == null) {
                return MethodResult.returns(new IntValue(0));
            }
            TextureData textureData = img.state.image.getImageTexture().getTextureData();
            if (!textureData.isPrepared()) textureData.prepare();
            Pixmap pixmap = textureData.consumePixmap();
            Color color = new Color(pixmap.getPixel(posX, posY));
            int red = (int) (color.r * 255f);
            int green = (int) (color.g * 255f);
            int blue = (int) (color.b * 255f);
            int rgb;
            if (img.state.image.colorDepth == 16) {
                rgb = (red & 0xF8) << 8 | (green & 0xFC) << 3 | (blue & 0xF8) >> 3;
            } else if (img.state.image.colorDepth == 15) {
                rgb = (red & 0xF8) << 7 | (green & 0xF8) << 2 | (blue & 0xF8) >> 3;
            } else {
                rgb = 255;
            }
            return MethodResult.returns(new IntValue(rgb));
        })),

        Map.entry("GETPOSITIONX", MethodSpec.of((self, args, ctx) ->
            MethodResult.returns(new IntValue(((ImageVariable) self).state.posX))
        )),

        Map.entry("GETPOSITIONY", MethodSpec.of((self, args, ctx) ->
            MethodResult.returns(new IntValue(((ImageVariable) self).state.posY))
        )),

        Map.entry("GETWIDTH", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int w = img.state.image != null ? img.state.image.width : 0;
            return MethodResult.returns(new IntValue(w));
        })),

        Map.entry("HIDE", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.visible = false;
            img.invalidate();
            return MethodResult.noReturn();
        })),

        Map.entry("ISAT", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            if (args.size() < 3) {
                throw new IllegalArgumentException("ISAT requires 3 arguments");
            }
            int posX = ArgumentHelper.getInt(args.get(0));
            int posY = ArgumentHelper.getInt(args.get(1));
            boolean checkAlpha = ArgumentHelper.getBoolean(args.get(2));
            boolean hit = img.isAt(posX, posY);
            if (hit && checkAlpha) {
                hit = img.getAlpha(posX - img.state.rect.left(),
                        posY - img.state.rect.top()) > 0;
            }
            return MethodResult.returns(BoolValue.of(hit));
        })),

        Map.entry("LOAD", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            String path = ArgumentHelper.getString(args.get(0));
            img.state.filename = path;
            img.loadFromVfs(ctx.getGame());
            img.state.visible = true;
            return MethodResult.noReturn();
        })),

        Map.entry("MERGEALPHA", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int posX = ArgumentHelper.getInt(args.get(0));
            int posY = ArgumentHelper.getInt(args.get(1));
            String maskName = ArgumentHelper.getString(args.get(2));
            Variable maskVar = ctx.getVariable(maskName);
            if (!(maskVar instanceof ImageVariable mask) || mask.state.image == null) {
                return MethodResult.noReturn();
            }
            // BlooMoo copies the mask's alpha into the image's own alpha channel at (posX, posY)
            // in image pixels, so the point is relative to the image and the light moves with it.
            Image own = img.state.image;
            if (own != null && (posX >= own.width || posY >= own.height)) {
                img.state.alphaMask = null;
            } else {
                img.state.alphaMask = new AlphaMaskBinding(mask, posX, posY);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("MONITORCOLLISION", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.monitorCollision = true;
            if (ctx != null && ctx.getGame() != null) {
                ctx.getGame().addCollisionMonitor(img);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("MOVE", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int dx = ArgumentHelper.getInt(args.get(0));
            int dy = ArgumentHelper.getInt(args.get(1));
            img.moveBy(dx, dy, ctx != null ? ctx.getGame() : null);
            return MethodResult.noReturn();
        })),

        Map.entry("REMOVEMONITORCOLLISION", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.monitorCollision = false;
            if (ctx != null && ctx.getGame() != null) {
                ctx.getGame().removeCollisionMonitor(img);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("MONITORCOLLISIONALPHA", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.monitorCollisionAlpha = true;
            return MethodResult.noReturn();
        })),

        Map.entry("REMOVEMONITORCOLLISIONALPHA", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.monitorCollisionAlpha = false;
            return MethodResult.noReturn();
        })),

        Map.entry("SETCLIPPING", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            int xL = ArgumentHelper.getInt(args.get(0));
            int yTop = ArgumentHelper.getInt(args.get(1));
            int xR = ArgumentHelper.getInt(args.get(2));
            int yBottom = ArgumentHelper.getInt(args.get(3));
            img.state.clippingRect = new CanvasRect(xL, yTop, xR, yBottom);
            return MethodResult.noReturn();
        })),

        Map.entry("SETOPACITY", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.setPendingOpacity(ArgumentHelper.getInt(args.get(0)));
            return MethodResult.noReturn();
        })),

        Map.entry("INVALIDATE", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.invalidate();
            return MethodResult.noReturn();
        })),

        Map.entry("SETPOSITION", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.posX = ArgumentHelper.getInt(args.get(0)) - img.state.anchorX;
            img.state.posY = ArgumentHelper.getInt(args.get(1)) - img.state.anchorY;
            img.state.updateRect();
            img.invalidate();
            if (ctx != null && ctx.getGame() != null) {
                ctx.getGame().markCollisionDirty(img);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("SETANCHOR", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            if (args.isEmpty()) {
                throw new IllegalArgumentException("SETANCHOR requires arguments");
            }

            if (args.size() >= 2) {
                img.state.anchorX = ArgumentHelper.getInt(args.get(0));
                img.state.anchorY = ArgumentHelper.getInt(args.get(1));
                return MethodResult.noReturn();
            }

            String anchor = ArgumentHelper.getString(args.get(0)).toUpperCase(Locale.ROOT);
            int width = img.state.image != null ? img.state.image.width : img.state.rect.width();
            int height = img.state.image != null ? img.state.image.height : img.state.rect.height();
            switch (anchor) {
                case "CENTER" -> {
                    img.state.anchorX = width / 2;
                    img.state.anchorY = height / 2;
                }
                case "LEFTUPPER" -> {
                    img.state.anchorX = 0;
                    img.state.anchorY = 0;
                }
                case "RIGHTUPPER" -> {
                    img.state.anchorX = width;
                    img.state.anchorY = 0;
                }
                case "LEFTLOWER" -> {
                    img.state.anchorX = 0;
                    img.state.anchorY = height;
                }
                case "RIGHTLOWER" -> {
                    img.state.anchorX = width;
                    img.state.anchorY = height;
                }
                case "LEFT" -> {
                    img.state.anchorX = 0;
                    img.state.anchorY = height / 2;
                }
                case "RIGHT" -> {
                    img.state.anchorX = width;
                    img.state.anchorY = height / 2;
                }
                case "TOP" -> {
                    img.state.anchorX = width / 2;
                    img.state.anchorY = 0;
                }
                case "BOTTOM" -> {
                    img.state.anchorX = width / 2;
                    img.state.anchorY = height;
                }
                default -> Gdx.app.log("ImageVariable", "Unknown anchor: " + anchor);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("SETPRIORITY", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.setPriority(ArgumentHelper.getInt(args.get(0)));
            return MethodResult.noReturn();
        })),

        Map.entry("SHOW", MethodSpec.of((self, args, ctx) -> {
            ImageVariable img = (ImageVariable) self;
            img.state.visible = true;
            img.invalidate();
            return MethodResult.noReturn();
        }))
    );

    @Override
    public String toString() {
        return "ImageVariable[" + name + ", file=" + state.filename + ", visible=" + state.visible + "]";
    }
}
