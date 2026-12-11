package pl.genschu.bloomooemulator.engine.physics;

import org.junit.jupiter.api.Test;
import org.ode4j.ode.DBody;
import pl.genschu.bloomooemulator.TestEnvironment;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ODEPhysicsTimerTest {
    @Test
    void resumeSnapshotsClockForFirstPhysicsStep() {
        AtomicLong nanos = new AtomicLong(1_000_000_000L);
        AtomicLong millis = new AtomicLong(1_000L);
        ODEPhysicsTimer timer = new ODEPhysicsTimer(nanos::get, millis::get);

        timer.resume();
        nanos.addAndGet(34_100L);

        assertEquals(0.0000341, timer.calculateStepSize(), 1e-12);
    }

    @Test
    void repeatedResumeDoesNotDiscardElapsedTime() {
        AtomicLong nanos = new AtomicLong(1_000_000_000L);
        AtomicLong millis = new AtomicLong(1_000L);
        ODEPhysicsTimer timer = new ODEPhysicsTimer(nanos::get, millis::get);

        timer.resume();
        nanos.addAndGet(5_000_000L);
        timer.resume();

        assertEquals(0.005, timer.calculateStepSize(), 1e-12);
    }

    @Test
    void moveObjectsReportsTheWholeFrameWhileTheWorldStepsAtMostThirtyMilliseconds() {
        // RiWC, NUREK.cnv: a 16 fps animation (DMM_RUNNER) drives WTEST^MOVEOBJECTS and the
        // crane is pushed with MOVEOBJECTS()*4000*16. Sekai reports the ~62 ms frame although
        // ODE advances only 30 ms; with the capped value the crane could barely lift itself.
        TestEnvironment.init();
        ODEPhysicsEngine physics = new ODEPhysicsEngine();
        physics.init();
        try {
            AtomicLong nanos = new AtomicLong(1_000_000_000L);
            physics.timer = new ODEPhysicsTimer(nanos::get, () -> 0L);
            physics.setGravity(0.0, -100.0, 0.0);
            physics.createBody(501, 8.0, 0.0, 0.0, 0.0, 0.0, 100.0, 1, 2, 16.0, 16.0, 16.0);
            physics.start();

            nanos.addAndGet(62_500_000L);

            assertEquals(0.0625, physics.stepSimulation(), 1e-9);
            DBody body = (DBody) physics.getGameObjects().stream()
                    .filter(go -> go.getId() == 501).findFirst().orElseThrow().getBody();
            assertEquals(-3.0, body.getLinearVel().get1(), 1e-9); // 30 ms of g = -100
        } finally {
            physics.shutdown();
        }
    }
}
