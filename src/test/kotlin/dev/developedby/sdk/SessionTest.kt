package dev.developedby.sdk

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 명세 2절(1.2.2) — 잠금을 보유한 채 포트를 부르지 않는다. JVM의 `synchronized`는 같은 스레드가 다시 들어갈 수 있어 같은 스레드에서 읽는
 * `state`는 멈추지 않지만, 로거 · 난수가 다른 스레드(UI 스레드 등)에서 `state`를 읽고 기다리면 멈췄다. 예전에는 `start`가
 * `random.uuid()`를, 지문 계산이 `logger.warn` · `random.uuid()`를 세션 잠금 안에서 불렀다.
 */
class SessionTest {
    /** 부를 때마다 다른 스레드에서 세션 상태를 읽고 끝나기를 기다리는 로거 · 난수다. */
    private class StateReader : LogSink, RandomSource {
        val session = AtomicReference<LicenseSession?>(null)
        val warns = AtomicInteger()
        private val uuids = AtomicInteger()

        private fun readElsewhere() {
            val s = session.get() ?: return
            thread(isDaemon = true) { s.state }.join()
        }

        override fun debug(message: String) {}

        override fun info(message: String) {}

        override fun warn(message: String) {
            readElsewhere()
            warns.incrementAndGet()
        }

        override fun nextDouble(): Double {
            readElsewhere()
            return 0.5
        }

        override fun uuid(): String {
            readElsewhere()
            return "00000000-0000-4000-8000-%012d".format(uuids.incrementAndGet())
        }
    }

    /** 예약을 받기만 하고 돌리지 않는다 — 시작한 획득이 네트워크로 나가지 않게. */
    private object IdleScheduler : TaskScheduler {
        override fun after(delayMs: Long, task: Runnable): Cancel = Cancel {}

        override fun sleep(ms: Long) {}

        override fun wait(signal: Signal) {}
    }

    private fun stateReadingSession(): Pair<LicenseSession, StateReader> {
        val reader = StateReader()
        val client =
            LicenseClient(
                LicenseClient.Config(
                    "http://127.0.0.1:1",
                    "cli_01J9M0Y6X4N3Q8ZD5R2KT7VCPW",
                    "prod_01J9KZ3F7W2X8YQ4N6M5R1TBCD",
                    listOf("session.write"),
                    DeviceInfo("TEST-PC", "WINDOWS"),
                    Ports()
                        .store(MemoryCredentialStore())
                        .scheduler(IdleScheduler)
                        .random(reader)
                        .fingerprint { null }
                        .logger(reader),
                )
            )
        val session = client.session()
        reader.session.set(session)
        return session to reader
    }

    /** [run]이 끝나기를 기다린다 — 멈추면(교착) 시험 실패다. */
    private fun within(what: String, run: () -> Unit) {
        val done = CountDownLatch(1)
        thread(isDaemon = true) {
            run()
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS), "$what: 5초 안에 끝나지 않았다 — 잠금을 보유한 채 포트를 불렀다")
    }

    @Test
    fun portsReadingStateDoNotDeadlock() {
        val (session, reader) = stateReadingSession()
        within("start") { session.start() }
        assertTrue(session.state is SessionState.Starting)
        within("지문 계산(물러남)") { session.fingerprintHash() }
        assertEquals(1, reader.warns.get())
    }

    @Test
    fun fallbackFingerprintAdoptedOnce() {
        val (session, reader) = stateReadingSession()
        val hashes = ConcurrentLinkedQueue<String>()
        val gate = CountDownLatch(1)
        within("동시 지문 계산") {
            val workers =
                (1..16).map {
                    thread(isDaemon = true) {
                        gate.await()
                        hashes.add(session.fingerprintHash())
                    }
                }
            gate.countDown()
            workers.forEach { it.join() }
        }
        assertEquals(16, hashes.size)
        assertEquals(1, hashes.toSet().size, "동시에 물러나도 ID는 하나다")
        assertEquals(1, reader.warns.get())
    }
}
