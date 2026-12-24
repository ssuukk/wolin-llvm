package wolin

// Bounded byte/UTF-8 buffer helper for caller-owned RAM buffers.
// `cap` is the total writable byte count including the NUL terminator;
// `len` is the current data length (0..cap-1). `attach` captures the
// buffer address with `addrOf`, so a StrBuf is 4 bytes of state and does
// not own storage. Use ReuByteBuf for buffers beyond 255 bytes.

private const val STRBUF_POW10: uword[5] = [10000, 1000, 100, 10, 1]

struct StrBuf {
    var addr: uword = 0
    var len: ubyte = 0
    var cap: ubyte = 0
}

impl StrBuf {
    fun attach(volatile var buf: ubyte[], capacity: ubyte) {
        this.addr = addrOf(buf)
        this.cap = capacity
        this.len = 0
        if (capacity > 0) {
            var p: ubyte^(this.addr)
            p = 0
        }
    }

    fun clear() {
        this.len = 0
        if (this.cap > 0) {
            var p: ubyte^(this.addr)
            p = 0
        }
    }

    fun byteAt(idx: ubyte): ubyte {
        if (idx >= this.len) return 0
        val p: ubyte^(this.addr + idx.toUword())
        return p
    }

    fun isFull(): bool {
        return this.cap == 0 || this.len >= this.cap - 1
    }

    private fun terminate() {
        if (this.cap > 0) {
            var p: ubyte^(this.addr + this.len.toUword())
            p = 0
        }
    }

    fun setBytes(src: ubyte[], count: ubyte): ubyte {
        var limit: ubyte = this.cap
        if (limit > 0) limit--
        var n: ubyte = 0
        while (n < count && n < limit) {
            var p: ubyte^(this.addr + n.toUword())
            p = src[n]
            n++
        }
        this.len = n
        this.terminate()
        return this.len
    }

    fun set(s: string): ubyte {
        var limit: ubyte = this.cap
        if (limit > 0) limit--
        var n: ubyte = 0
        while (n < limit && s[n] != 0) {
            var p: ubyte^(this.addr + n.toUword())
            p = s[n]
            n++
        }
        this.len = n
        this.terminate()
        return this.len
    }

    fun append(s: string): ubyte {
        if (this.cap == 0) return 0
        val limit: ubyte = this.cap - 1
        var i: ubyte = 0
        while (this.len < limit && s[i] != 0) {
            var p: ubyte^(this.addr + this.len.toUword())
            p = s[i]
            this.len++
            i++
        }
        this.terminate()
        return this.len
    }

    fun appendByte(b: ubyte): bool {
        if (this.cap == 0 || this.len >= this.cap - 1) return false
        var p: ubyte^(this.addr + this.len.toUword())
        p = b
        this.len++
        this.terminate()
        return true
    }

    fun appendBytes(src: ubyte[], count: ubyte): ubyte {
        if (this.cap == 0) return 0
        val limit: ubyte = this.cap - 1
        var i: ubyte = 0
        while (this.len < limit && i < count) {
            var p: ubyte^(this.addr + this.len.toUword())
            p = src[i]
            this.len++
            i++
        }
        this.terminate()
        return this.len
    }

    // Decimal formatting by POW10 subtraction (avoids 16-bit hardware division).
    fun appendDec(value: uword): ubyte {
        if (this.cap == 0) return 0
        val limit: ubyte = this.cap - 1
        var v: uword = value
        var started: bool = false
        var i: ubyte = 0
        while (i < 5) {
            val d: uword = STRBUF_POW10[i.toUword()]
            var digit: ubyte = 0
            while (v >= d) {
                v = v - d
                digit++
            }
            if (digit != 0 || started || i == 4) {
                if (this.len < limit) {
                    var p: ubyte^(this.addr + this.len.toUword())
                    p = a'0' + digit
                    this.len++
                }
                started = true
            }
            i++
        }
        this.terminate()
        return this.len
    }

    // Uppercase 4-digit hex for a uword.
    fun appendHex(value: uword): ubyte {
        if (this.cap == 0) return 0
        val limit: ubyte = this.cap - 1
        var shift: uword = 12
        var count: ubyte = 0
        while (count < 4) {
            val nibble: ubyte = (value shr shift).toUbyte() & 0x0f
            val ch: ubyte = if (nibble < 10) a'0' + nibble else a'A' + (nibble - 10)
            if (this.len < limit) {
                var p: ubyte^(this.addr + this.len.toUword())
                p = ch
                this.len++
            }
            shift = shift - 4
            count++
        }
        this.terminate()
        return this.len
    }

    fun appendByteHex(b: ubyte): ubyte {
        if (this.cap == 0) return 0
        val limit: ubyte = this.cap - 1
        var count: ubyte = 0
        while (count < 2) {
            val nibble: ubyte = if (count == 0) (b ushr 4) else (b & 0x0f)
            val ch: ubyte = if (nibble < 10) a'0' + nibble else a'A' + (nibble - 10)
            if (this.len < limit) {
                var p: ubyte^(this.addr + this.len.toUword())
                p = ch
                this.len++
            }
            count++
        }
        this.terminate()
        return this.len
    }

    fun truncate(maxBytes: ubyte) {
        if (maxBytes < this.len) {
            this.len = maxBytes
            this.terminate()
        }
    }

    // Truncate to at most maxBytes without leaving a partial UTF-8 sequence.
    fun truncateUtf8(maxBytes: ubyte): ubyte {
        if (maxBytes < this.len) this.len = maxBytes
        if (this.len > 0) {
            var pos: ubyte = this.len
            while (pos > 0 && (this.byteAt(pos - 1) & 0xc0) == 0x80) pos--
            if (pos > 0) {
                val lead: ubyte = this.byteAt(pos - 1)
                var need: ubyte = 1
                if ((lead & 0xe0) == 0xc0) need = 2
                else if ((lead & 0xf0) == 0xe0) need = 3
                else if ((lead & 0xf8) == 0xf0) need = 4
                val available: ubyte = this.len - (pos - 1)
                if (available < need) this.len = pos - 1
            }
        }
        this.terminate()
        return this.len
    }
}
