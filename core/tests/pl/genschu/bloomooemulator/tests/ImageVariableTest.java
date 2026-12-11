package pl.genschu.bloomooemulator.tests;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.builders.ContextBuilder;
import pl.genschu.bloomooemulator.builders.MethodHelper;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasRect;
import pl.genschu.bloomooemulator.interpreter.values.BoolValue;
import pl.genschu.bloomooemulator.interpreter.values.IntValue;
import pl.genschu.bloomooemulator.interpreter.values.StringValue;
import pl.genschu.bloomooemulator.interpreter.variable.ImageVariable;
import pl.genschu.bloomooemulator.objects.Image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageVariableTest {

    @BeforeAll
    static void boot() {
        TestEnvironment.init();
    }

    @Test
    void setOpacityWaitsForInvalidateBeforeChangingRenderedOpacity_s65ZamekRegression() {
        // Reksio i Ufo, S65_ZAMEK: SETOPACITY is staged and INVALIDATE applies it.
        ImageVariable image = new ImageVariable("IMGZAMEK");

        assertEquals(1.0f, image.getOpacity(), 0.0001f);

        image.callMethod("SETOPACITY", new IntValue(64));

        assertEquals(1.0f, image.getOpacity(), 0.0001f);

        image.callMethod("INVALIDATE");

        assertEquals(64.0f / 255.0f, image.getOpacity(), 0.0001f);
    }

    @Test
    void centerAnchorMakesSetPositionReferToImageCenter_footballMatchRegression() {
        ImageVariable image = new ImageVariable("BLUEBALL");
        image.state().rect = new CanvasRect(0, 0, 24, 24);

        image.callMethod("SETANCHOR", new StringValue("CENTER"));
        image.callMethod("SETPOSITION", new IntValue(250), new IntValue(124));

        assertEquals(238, image.getPosX());
        assertEquals(112, image.getPosY());
    }

    @Test
    void isAtUsesTopLeftScreenCoordinatesForImageBounds_wpzrMaskRegression() {
        ImageVariable image = new ImageVariable("MASKA_PRZESZKODY");
        image.state().rect = new CanvasRect(10, 20, 30, 40);

        assertTrue(image.callMethod("ISAT", new IntValue(15), new IntValue(25), new BoolValue(false))
                .returnValue().toBool().value());
        assertFalse(image.callMethod("ISAT", new IntValue(15), new IntValue(19), new BoolValue(false))
                .returnValue().toBool().value());
        assertFalse(image.callMethod("ISAT", new IntValue(15), new IntValue(41), new BoolValue(false))
                .returnValue().toBool().value());
        assertFalse(image.callMethod("ISAT", new IntValue(30), new IntValue(25), BoolValue.FALSE)
                .returnValue().toBool().value(), "right edge is exclusive");
        assertFalse(image.callMethod("ISAT", new IntValue(15), new IntValue(40), BoolValue.FALSE)
                .returnValue().toBool().value(), "bottom edge is exclusive");
    }

    @Test
    void getCenterUsesCanonicalTopDownBounds() {
        ImageVariable image = new ImageVariable("IMAGE");
        image.state().rect = new CanvasRect(10, 20, 30, 60);

        assertEquals(20, image.callMethod("GETCENTERX").returnValue().toInt().value());
        assertEquals(40, image.callMethod("GETCENTERY").returnValue().toInt().value());
    }

    @Test
    void isAtCanRejectTransparentPixels_wpzrObstacleMaskRegression() {
        Image pixels = new Image(2, 1, 0, 0, 16,
                new byte[]{0, 0, 0, 0}, new byte[]{0, (byte) 255}, 0);
        try {
            ImageVariable image = new ImageVariable("MASKA_PRZESZKODY");
            image.state().image = pixels;
            image.state().posX = 10;
            image.state().posY = 20;
            image.state().updateRect();

            assertTrue(image.callMethod("ISAT", new IntValue(10), new IntValue(20),
                    BoolValue.FALSE)
                    .returnValue().toBool().value());
            assertFalse(image.callMethod("ISAT", new IntValue(10), new IntValue(20),
                    BoolValue.TRUE)
                    .returnValue().toBool().value());
            assertTrue(image.callMethod("ISAT", new IntValue(11), new IntValue(20),
                    BoolValue.TRUE)
                    .returnValue().toBool().value());
        } finally {
            pixels.getImageTexture().dispose();
        }
    }

    @Test
    void mergeAlphaPlacesTheMaskRelativeToTheImage_riwcNurekLightRegression() {
        // RiWC, NUREK.cnv: IMG_WODA scrolls with the background (SETPOSITION(0, BKGOFSY-BKGY))
        // and BFITMP30 passes MERGEALPHA a point in the image's own pixels, so the light must
        // ride along with the image instead of drifting when the camera scrolls.
        Image water = new Image(800, 1200, 0, 0, 16, new byte[800 * 1200 * 2], null, 0);
        Image light = new Image(4, 2, 0, 0, 16, new byte[4 * 2 * 2], new byte[4 * 2], 0);
        try {
            ImageVariable woda = new ImageVariable("IMG_WODA");
            woda.state().image = water;
            woda.state().posX = 0;
            woda.state().posY = -200;
            woda.state().updateRect();
            ImageVariable mask = new ImageVariable("IMG_LIGHT");
            mask.state().image = light;
            Context context = new ContextBuilder().build();
            context.setVariable("IMG_WODA", woda);
            context.setVariable("IMG_LIGHT", mask);

            MethodHelper.callWithContext(context, woda, "MERGEALPHA",
                    new IntValue(254), new IntValue(560), new StringValue("IMG_LIGHT"));
            assertEquals(new CanvasRect(254, 360, 258, 362),
                    woda.getAlphaMask().boundsFor(woda.getRect(), light));

            woda.callMethod("SETPOSITION", new IntValue(0), new IntValue(-500));
            assertEquals(new CanvasRect(254, 60, 258, 62),
                    woda.getAlphaMask().boundsFor(woda.getRect(), light));

            // BFITMP31 switches the light off with a point past the image's right edge.
            MethodHelper.callWithContext(context, woda, "MERGEALPHA",
                    new IntValue(800), new IntValue(560), new StringValue("IMG_LIGHT"));
            assertNull(woda.getAlphaMask());
        } finally {
            water.getImageTexture().dispose();
            light.getImageTexture().dispose();
        }
    }
}
