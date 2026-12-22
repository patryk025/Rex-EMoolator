package pl.genschu.bloomooemulator.tests;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.builders.ContextBuilder;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.factories.VariableFactory;
import pl.genschu.bloomooemulator.interpreter.variable.ApplicationVariable;
import pl.genschu.bloomooemulator.interpreter.values.*;
import pl.genschu.bloomooemulator.interpreter.variable.RandVariable;
import pl.genschu.bloomooemulator.interpreter.variable.SignalHandler;
import pl.genschu.bloomooemulator.interpreter.variable.Variable;


import static org.junit.jupiter.api.Assertions.*;

class VariableCoreTest {
    private Context ctx;

    @BeforeAll
    static void boot() {
        TestEnvironment.init();
    }

    @BeforeEach
    void setUp() {
        ctx = new ContextBuilder().build();
    }

    @Test
    void testConvertPrimitives() {
        Variable intVar = VariableFactory.createVariable("INTEGER", "I", 42);

        Variable strVar = intVar.convertTo("STRING");
        assertEquals("STRING", strVar.type().name());
        assertEquals("42", strVar.value().toDisplayString());

        Variable dblVar = intVar.convertTo("DOUBLE");
        assertEquals("DOUBLE", dblVar.type().name());
        assertEquals(42.0, dblVar.value().toDouble().value());

        Variable boolVar = intVar.convertTo("BOOLEAN");
        assertEquals("BOOLEAN", boolVar.type().name());
        assertTrue(boolVar.value().toBool().value());
    }

    @Test
    void testConvertZeroToBool() {
        Variable zeroInt = VariableFactory.createVariable("INTEGER", "ZERO", 0);
        Variable boolVar = zeroInt.convertTo("BOOLEAN");
        assertFalse(boolVar.value().toBool().value());
    }

    @Test
    void testConvertStringTypes() {
        Variable strVar = VariableFactory.createVariable("STRING", "STR", "123.45");

        Variable intVar = strVar.convertTo("INTEGER");
        assertEquals(123, intVar.value().toInt().value());

        Variable dblVar = strVar.convertTo("DOUBLE");
        assertEquals(123.45, dblVar.value().toDouble().value());

        Variable boolVar = strVar.convertTo("BOOLEAN");
        assertFalse(boolVar.value().toBool().value());
    }

    @Test
    void testConvertStringTypes2() {
        Variable strVar = VariableFactory.createVariable("STRING", "STR", "123.55");

        Variable intVar = strVar.convertTo("INTEGER");
        assertEquals(123, intVar.value().toInt().value());

        Variable dblVar = strVar.convertTo("DOUBLE");
        assertEquals(123.55, dblVar.value().toDouble().value());

        Variable boolVar = strVar.convertTo("BOOLEAN");
        assertFalse(boolVar.value().toBool().value());
    }

    @Test
    void testConvertStringTypesWithBrokenValues() {
        Variable strVar = VariableFactory.createVariable("STRING", "STR", "123.55.55");

        Variable intVar = strVar.convertTo("INTEGER");
        assertEquals(123, intVar.value().toInt().value());

        Variable dblVar = strVar.convertTo("DOUBLE");
        assertEquals(123.55, dblVar.value().toDouble().value());

        Variable boolVar = strVar.convertTo("BOOLEAN");
        assertFalse(boolVar.value().toBool().value());
    }

    @Test
    void testConvertStringTypesWithScientificNotation() {
        Variable strVar = VariableFactory.createVariable("STRING", "STR", "123.55e12");

        Variable intVar = strVar.convertTo("INTEGER");
        assertEquals(123, intVar.value().toInt().value());

        Variable dblVar = strVar.convertTo("DOUBLE");
        assertEquals(123550000000000.00000, dblVar.value().toDouble().value());

        Variable boolVar = strVar.convertTo("BOOLEAN");
        assertFalse(boolVar.value().toBool().value());
    }

    @Test
    void testWithoutSignalRemovesSignalViaWithSignalContract() {
        SignalHandler handler = (variable, signalName, arguments) -> {};
        Variable app = new ApplicationVariable("APP").withSignal("ONTEST", handler);

        assertNotNull(app.getSignal("ONTEST"));

        Variable updated = app.withoutSignal("ONTEST");

        assertNull(updated.getSignal("ONTEST"));
    }

    @Test
    void testCopyAsThrowsWhenVariableDoesNotOverrideIt() {
        Variable app = new ApplicationVariable("APP");

        UnsupportedOperationException exception = assertThrows(
                UnsupportedOperationException.class,
                () -> app.copyAs("APP_1")
        );

        assertEquals("copyAs not implemented for APPLICATION variable", exception.getMessage());
    }

    @Test
    void testConvertToSameType() {
        Variable intVar = VariableFactory.createVariable("INTEGER", "I", 42);
        Variable converted = intVar.convertTo("INTEGER");

        assertSame(intVar, converted);
    }

    @Test
    void testConvertNonPrimitiveTypes() {
        Variable animoVar = new RandVariable("A");

        assertThrows(UnsupportedOperationException.class, () -> {
            animoVar.convertTo("STRING");
        });
    }

}
