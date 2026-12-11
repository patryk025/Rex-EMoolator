package pl.genschu.bloomooemulator.engine.physics;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.ode4j.math.DQuaternionC;
import org.ode4j.ode.DBody;
import org.ode4j.ode.DFixedJoint;
import org.ode4j.ode.DHingeJoint;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.geometry.coordinates.PhysicsPoint;
import pl.genschu.bloomooemulator.world.GameObject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class ODEPhysicsJointTest {
    @BeforeAll
    static void boot() {
        TestEnvironment.init();
    }

    @Test
    void worldUsesSekaiErrorReductionAndConstraintMixing() {
        ODEPhysicsEngine physics = new ODEPhysicsEngine();
        physics.init();
        try {
            assertEquals(0.8, physics.world.getERP());
            assertEquals(1e-5, physics.world.getCFM());
        } finally {
            physics.shutdown();
        }
    }

    @Test
    void joinWithEqualZeroStopsWeldsTheBodies() {
        ODEPhysicsEngine physics = new ODEPhysicsEngine();
        physics.init();
        try {
            physics.setGravity(0.0, -100.0, 0.0);
            physics.createBody(1, 0.09, 2.2, 2.2, 0.0, 0.0, 100.0, 1, 2, 5.0, 5.0, 5.0);
            physics.createBody(2, 0.03, 2.2, 2.2, 0.0, 0.0, 100.0, 1, 2, 8.0, 8.0, 8.0);
            physics.setPosition(1, new PhysicsPoint(0.0, 0.0, 0.0));
            physics.setPosition(2, new PhysicsPoint(41.0, 0.0, 0.0));
            // NUREK: JOIN(119, 118, x, y, 0, 0, 0, 0), anchor at the first body's centre.
            physics.addJoint(1, 2, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0);
            assertInstanceOf(DFixedJoint.class, object(physics, 1).getJoint());

            // Push the outer body up and along the hinge's free direction (about its Y axis).
            // The pair may tumble as a whole, but a weld keeps its shape: same distance and the
            // same orientation on both bodies, where a plain hinge would let them turn apart.
            for (int i = 0; i < 60; i++) {
                physics.addForce(2, 0.0, 20.0, 20.0);
                physics.stepSimulation(0.03);
            }

            DBody a = body(physics, 1);
            DBody b = body(physics, 2);
            assertEquals(41.0, a.getPosition().distance(b.getPosition()), 0.5);
            DQuaternionC qa = a.getQuaternion();
            DQuaternionC qb = b.getQuaternion();
            double dot = Math.abs(qa.get0() * qb.get0() + qa.get1() * qb.get1()
                    + qa.get2() * qb.get2() + qa.get3() * qb.get3());
            assertEquals(1.0, dot, 1e-3);
        } finally {
            physics.shutdown();
        }
    }

    @Test
    void joinWithDistinctStopsStaysAHinge() {
        ODEPhysicsEngine physics = new ODEPhysicsEngine();
        physics.init();
        try {
            physics.createBody(1, 0.1, 0.01, 0.01, 0.0, 0.0, 100.0, 1, 2, 3.0, 3.0, 3.0);
            physics.createBody(2, 0.1, 0.01, 0.01, 0.0, 0.0, 100.0, 1, 2, 3.0, 3.0, 3.0);
            physics.setPosition(2, new PhysicsPoint(0.0, 24.0, 0.0));
            physics.addJoint(1, 2, 0.0, 16.0, 0.0, 0.0,
                    Math.toRadians(-180), Math.toRadians(180), 0.0, 0.0, 1.0);

            assertInstanceOf(DHingeJoint.class, object(physics, 1).getJoint());
        } finally {
            physics.shutdown();
        }
    }

    private static GameObject object(ODEPhysicsEngine physics, int id) {
        return physics.getGameObjects().stream().filter(go -> go.getId() == id).findFirst().orElseThrow();
    }

    private static DBody body(ODEPhysicsEngine physics, int id) {
        return (DBody) object(physics, id).getBody();
    }
}
