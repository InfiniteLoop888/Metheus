package dev.kroma.open

import org.junit.Assert.*
import org.junit.Test

class ApiQueueTest {
    @Test fun firstComeFirstServed() {
        val q = ApiFifo(3)
        val a = q.enqueue()!!; val b = q.enqueue()!!; val c = q.enqueue()!!
        assertNull(q.enqueue())
        assertFalse(q.tryAcquire(b) { true }); assertFalse(q.tryAcquire(c) { true })   // 后面的不能抢先
        assertTrue(q.tryAcquire(a) { true }); assertFalse(q.tryAcquire(b) { true })     // 占着时别人拿不到
        assertFalse(q.tryAcquire(a) { true })                                           // 已经不在队列里
        assertEquals(1, q.position(b)); assertEquals(2, q.position(c)); assertEquals(0, q.position(a))
        q.release(); assertTrue(q.tryAcquire(b) { true }); q.release(); assertTrue(q.tryAcquire(c) { true }); q.release()
        assertFalse(q.held)
    }
    @Test fun idleGateCancelAndRefill() {
        val q = ApiFifo(2)
        val a = q.enqueue()!!; val b = q.enqueue()!!
        assertFalse(q.tryAcquire(a) { false })            // 有生成在跑：等
        assertEquals(1, q.position(a))
        q.cancel(a)                                       // 等的人断开：让出位置
        assertFalse(q.tryAcquire(b) { false }); assertTrue(q.tryAcquire(b) { true }); q.release()
        assertNotNull(q.enqueue()); assertNotNull(q.enqueue())   // 容量按在等的算（占着的不算）
        assertNull(q.enqueue())
        assertEquals(2, q.waiting)
    }
}
