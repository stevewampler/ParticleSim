package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Constraint
import particlesim.physics.Drag
import particlesim.physics.FixedPosition
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.Spring
import particlesim.physics.UniformGravity
import particlesim.record.CheckpointReader
import particlesim.record.CheckpointWriter
import particlesim.record.applyCheckpoint
import particlesim.record.captureCheckpoint
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §12.7 sleeping: who falls asleep and when, what a sleeper skips, and everything that wakes one. */
class SleepSystemTest {
    /** Balls of radius 0.1 in group "g" on a floor at y = 0, under gravity, sleeping. */
    private class World(val extraForces: List<Force> = emptyList(), val constraints: List<Constraint> = emptyList()) {
        val store = ParticleStore()
        val groups = Groups()
        val dt = 1.0 / 240
        var t = 0.0
        val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "floor")
        val floorContacts = CollisionSystem(listOf(ParticleColliderRule("g", floor, restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.5)))
        val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.5)), iterations = 4)
        val sleep = SleepSystem(listOf("g"))
        val forces get() = listOf<Force>(UniformGravity("g", Vector3(0.0, -9.81, 0.0))) + extraForces
        val integrator = Integrator()

        fun ball(p: Vector3, v: Vector3 = Vector3.ZERO): Int =
            store.create(position = p, velocity = v, radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }

        fun step() {
            integrator.step(store, groups, forces, constraints, t, dt)
            t += dt
            floorContacts.resolve(store, groups, t, dt)
            contacts.resolve(store, groups, constraints)
            sleep.update(store, groups, forces, constraints, dt)
        }

        fun run(seconds: Double) = repeat((seconds / dt).toInt()) { step() }
    }

    @Test
    fun `a ball at rest on the floor sleeps after the rest duration, not before, and then goes nowhere`() {
        val w = World()
        val id = w.ball(Vector3(0.0, 0.1, 0.0))
        w.run(SleepSystem.REST_DURATION - 0.05)
        assertFalse(w.store.isAsleep(id))
        w.run(0.1)
        assertTrue(w.store.isAsleep(id))
        assertEquals(1, w.store.asleepCount)
        val p = w.store.position(id)
        w.run(1.0)
        assertEquals(p, w.store.position(id), "frozen")
        assertEquals(Vector3.ZERO, w.store.velocity(id))
    }

    @Test
    fun `a ball thrown up passes slowly through the top of its arc without sleeping`() {
        val w = World()
        val id = w.ball(Vector3(0.0, 0.1, 0.0), v = Vector3(0.0, 5.0, 0.0))
        repeat((0.8 / w.dt).toInt()) { w.step(); assertFalse(w.store.isAsleep(id), "asleep at ${w.t}") }
    }

    @Test
    fun `field forces skip a sleeper, and the integrator moves it not at all`() {
        val store = ParticleStore()
        val groups = Groups()
        val id = store.create(position = Vector3(0.0, 5.0, 0.0), velocity = Vector3(1.0, 0.0, 0.0)).also { groups.add("g", it) }
        store.sleep(id)
        for (force in listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)), Drag("g", 1.0, air = Vector3(3.0, 0.0, 0.0)))) {
            val chunk = ChunkAccumulator(1)
            force.accumulate(store, groups, 0.0, chunk, 0, 1)
            assertEquals(Vector3.ZERO, chunk.at(store.slotOf(id)))
        }
        Integrator().step(store, groups, listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0))), emptyList(), 0.0, 0.01)
        assertEquals(Vector3(0.0, 5.0, 0.0), store.position(id))
        store.wake(id)
        assertFalse(store.isAsleep(id))
        assertEquals(0.0, store.restTime(id))
    }

    @Test
    fun `a ball dropped onto a sleeper wakes it, and one resting on a sleeper doesn't`() {
        val w = World()
        val bottom = w.ball(Vector3(0.0, 0.1, 0.0))
        w.run(1.0)
        assertTrue(w.store.isAsleep(bottom))
        // Resting on top, settling gently from just above: the sleeper holds it like the floor.
        val top = w.ball(Vector3(0.0, 0.301, 0.0))
        w.run(1.0)
        assertTrue(w.store.isAsleep(bottom))
        assertEquals(0.3, w.store.position(top).y, 0.01)
        // A ball dropped from a metre lands on the stack and wakes what it hits.
        w.ball(Vector3(0.0, 1.3, 0.0))
        var woken = false
        repeat((0.6 / w.dt).toInt()) { w.step(); if (!w.store.isAsleep(top)) woken = true }
        assertTrue(woken)
    }

    @Test
    fun `when its support slides away a sleeper wakes and falls`() {
        val w = World()
        val support = w.ball(Vector3(0.0, 0.1, 0.0))
        val top = w.ball(Vector3(0.0, 0.3, 0.0))
        w.run(1.5)
        assertTrue(w.store.isAsleep(top) && w.store.isAsleep(support))
        // Knock the support out sideways.
        w.store.wake(support)
        w.store.setVelocity(support, Vector3(3.0, 0.0, 0.0))
        w.run(1.0)
        assertTrue(w.store.position(top).y < 0.15, "top fell to ${w.store.position(top).y}")
    }

    @Test
    fun `a spring whose other end moves wakes a sleeper, and a pinning constraint wakes what it pins`() {
        val s = World()
        val a = s.ball(Vector3(0.0, 0.1, 0.0))
        val b = s.ball(Vector3(1.0, 0.1, 0.0))
        s.run(1.0)
        assertTrue(s.store.isAsleep(a) && s.store.isAsleep(b))
        s.store.wake(b)
        s.store.setVelocity(b, Vector3(2.0, 0.0, 0.0))
        s.sleep.update(s.store, s.groups, listOf(Spring(a, b, restLength = 1.0, stiffness = 100.0)), emptyList(), s.dt)
        assertFalse(s.store.isAsleep(a))
        val w = World()
        val c = w.ball(Vector3(0.0, 0.1, 0.0))
        w.run(1.0)
        assertTrue(w.store.isAsleep(c))
        w.groups.add("held", c)
        w.sleep.update(w.store, w.groups, emptyList(), listOf(FixedPosition("held", Vector3(0.0, 1.0, 0.0))), w.dt)
        assertFalse(w.store.isAsleep(c))
    }

    @Test
    fun `a moving collider wakes a sleeper it touches, and wakeAll wakes everything`() {
        val w = World()
        val id = w.ball(Vector3(0.0, 0.1, 0.0))
        w.run(1.0)
        assertTrue(w.store.isAsleep(id))
        val paddle = BoxCollider(VectorExpr.of { t -> Vector3(-1.0 + t, 0.1, 0.0) }, Vector3(0.5, 0.5, 0.5), name = "paddle")
        val sweep = CollisionSystem(listOf(ParticleColliderRule("g", paddle, restitution = 0.0)))
        var t = 0.0
        while (t < 1.0 && w.store.isAsleep(id)) { t += w.dt; sweep.resolve(w.store, w.groups, t, w.dt) }
        assertFalse(w.store.isAsleep(id))
        w.run(1.0)
        assertTrue(w.store.asleepCount > 0)
        w.sleep.wakeAll(w.store)
        assertEquals(0, w.store.asleepCount)
    }

    @Test
    fun `a checkpoint carries who is asleep and how long the others have rested`() {
        val w = World()
        val asleep = w.ball(Vector3(0.0, 0.1, 0.0))
        w.run(1.0)
        val resting = w.ball(Vector3(1.0, 0.1, 0.0))
        w.run(0.2)
        val checkpoint = captureCheckpoint(w.store, w.groups, listOf("g"), emptyList(), emptySet(), w.t, 0L, sleep = w.sleep)
        val base = File(Files.createTempDirectory("sleep-checkpoint").toFile(), "cp")
        CheckpointWriter.write(checkpoint, base)
        val back = World()
        applyCheckpoint(back.store, back.groups, emptyMap(), CheckpointReader.read(base), sleep = back.sleep)
        assertTrue(back.store.isAsleep(asleep))
        assertFalse(back.store.isAsleep(resting))
        assertEquals(w.store.restTime(resting), back.store.restTime(resting), 1e-12)
        // And it carries on exactly as the original does.
        w.run(0.5)
        back.t = checkpoint.t
        back.run(0.5)
        assertEquals(w.store.position(resting), back.store.position(resting))
        assertEquals(w.store.isAsleep(resting), back.store.isAsleep(resting))
    }

    @Test
    fun `a mesh spring whose other end moves wakes a sleeper, and a broken one doesn't`() {
        val s = World()
        val a = s.ball(Vector3(0.0, 0.1, 0.0))
        val b = s.ball(Vector3(1.0, 0.1, 0.0))
        val c = s.ball(Vector3(2.0, 0.1, 0.0))
        s.run(1.0)
        assertTrue(listOf(a, b, c).all { s.store.isAsleep(it) })
        val mesh = particlesim.physics.MeshSprings(listOf(particlesim.surface.Grid.Edge(a, b), particlesim.surface.Grid.Edge(b, c)), s.store, stiffness = 100.0)
        mesh.breakEdge(mesh.edgeIndexOf(b, c))
        s.store.wake(b)
        s.store.setVelocity(b, Vector3(2.0, 0.0, 0.0))
        s.sleep.update(s.store, s.groups, listOf(mesh), emptyList(), s.dt)
        assertFalse(s.store.isAsleep(a), "pulled through the mesh")
        assertTrue(s.store.isAsleep(c), "its spring has torn")
    }
}
