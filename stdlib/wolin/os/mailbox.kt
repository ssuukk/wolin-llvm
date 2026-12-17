package wolin.os

// Fixed-capacity 16-entry ring-buffer mailbox passing 16-bit `uword` messages
// (command words, heap addresses, or indices) safely between tasks.

const val MAILBOX_CAPACITY: ubyte = 16
private const val MAILBOX_MASK: ubyte = 15

struct Mailbox {
    var buf: uword[16]
    var head: ubyte
    var tail: ubyte
    var len: ubyte
    var sendWaiters: WaitQueue
    var recvWaiters: WaitQueue
}

impl Mailbox {
    fun init() {
        this.head = 0
        this.tail = 0
        this.len = 0
        osWaitQueueInit(this.sendWaiters)
        osWaitQueueInit(this.recvWaiters)
    }

    fun count(): ubyte {
        osLock()
        val n: ubyte = this.len
        osUnlock()
        return n
    }

    fun trySend(msg: uword): bool {
        osLock()
        defer { osUnlock() }
        if (this.len >= MAILBOX_CAPACITY) {
            return false
        }
        this.buf[this.tail] = msg
        this.tail = (this.tail + 1) & MAILBOX_MASK
        this.len++
        val waiter: ubyte = osWaitQueuePop(addrOf(this.recvWaiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        }
        return true
    }

    noinline fun send(msg: uword, timeout: uword = 0): bool {
        osLock()
        defer { osUnlock() }
        while (this.len >= MAILBOX_CAPACITY) {
            val res: ubyte = osBlockOnQueue(addrOf(this.sendWaiters), timeout)
            if (res != WaitResult.OK) {
                return false
            }
        }
        this.buf[this.tail] = msg
        this.tail = (this.tail + 1) & MAILBOX_MASK
        this.len++
        val waiter: ubyte = osWaitQueuePop(addrOf(this.recvWaiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        }
        return true
    }

    fun tryRecv(var msg: uword^): bool {
        osLock()
        defer { osUnlock() }
        if (this.len == 0) {
            return false
        }
        msg = this.buf[this.head]
        this.head = (this.head + 1) & MAILBOX_MASK
        this.len--
        val waiter: ubyte = osWaitQueuePop(addrOf(this.sendWaiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        }
        return true
    }

    noinline fun recv(var msg: uword^, timeout: uword = 0): bool {
        osLock()
        defer { osUnlock() }
        while (this.len == 0) {
            val res: ubyte = osBlockOnQueue(addrOf(this.recvWaiters), timeout)
            if (res != WaitResult.OK) {
                return false
            }
        }
        msg = this.buf[this.head]
        this.head = (this.head + 1) & MAILBOX_MASK
        this.len--
        val waiter: ubyte = osWaitQueuePop(addrOf(this.sendWaiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        }
        return true
    }

    fun recvBlocking(): uword {
        var out: uword = 0
        this.recv(out, 0)
        return out
    }
}
