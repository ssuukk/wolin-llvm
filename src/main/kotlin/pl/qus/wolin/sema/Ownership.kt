package pl.qus.wolin.sema

import java.util.IdentityHashMap

/** The best-effort compile-time state of one `own T` handle. */
enum class OwnState { OWNED, MOVED, MAYBE_MOVED }

/**
 * Tracks the ownership state of `own T` locals and parameters while a
 * function body is checked.
 *
 * The checker is best effort: it rejects the uses it can see, but runtime
 * safety never depends on it — moving zeroes the source and a drop tests the
 * handle before freeing.
 *
 * States live in a stack of frames. A function body (including a
 * monomorphised function checked from inside another call) gets its own
 * frame, and a non-inlined lambda gets one too, so an inner body cannot see
 * the outer owner names. An inlined lambda pushes no frame: its body is
 * spliced into the caller, so locals and moves share the caller's state.
 * Conditional branches are checked from a saved snapshot and the states
 * they leave are merged at the join.
 */
class Ownership {
    private val frames = ArrayDeque<MutableMap<Symbol.DataSymbol, OwnState>>()
    private val loopBases = ArrayDeque<Map<Symbol.DataSymbol, OwnState>>()
    private val borrowScopes = ArrayDeque<MutableSet<Symbol.DataSymbol>>()

    init {
        frames.addLast(IdentityHashMap())
    }

    /** Drops every tracked state; called when a whole program is re-checked. */
    fun reset() {
        frames.clear()
        frames.addLast(IdentityHashMap())
        loopBases.clear()
        borrowScopes.clear()
    }

    /** Enters a function or non-inlined lambda body: a fresh ownership frame. */
    fun enterFunction() {
        frames.addLast(IdentityHashMap())
    }

    /** Leaves the innermost function/lambda frame. */
    fun leaveFunction() {
        if (frames.size > 1) frames.removeLast()
    }

    /** Marks a freshly declared `own T` local or parameter as owning its value. */
    fun declare(symbol: Symbol.DataSymbol) {
        frames.last()[symbol] = OwnState.OWNED
    }

    /** The tracked state of [symbol], or null when it is not an owner. */
    fun state(symbol: Symbol.DataSymbol): OwnState? =
        frames.asReversed().firstNotNullOfOrNull { it[symbol] }

    /** Rejects a read of an owner that is moved or possibly moved. */
    fun use(symbol: Symbol.DataSymbol, name: String) {
        when (state(symbol)) {
            OwnState.MOVED -> throw SemaException("use of moved value $name")
            OwnState.MAYBE_MOVED -> throw SemaException("$name may have been moved")
            else -> Unit
        }
    }

    /**
     * Starts tracking the owners borrowed by the arguments of one call. The
     * set is live from the borrow argument's position to the end of the call.
     */
    fun beginBorrowScope() {
        borrowScopes.addLast(
            java.util.Collections.newSetFromMap(IdentityHashMap<Symbol.DataSymbol, Boolean>()),
        )
    }

    /** Ends the innermost call's borrow lifetime. */
    fun endBorrowScope() {
        if (borrowScopes.isNotEmpty()) borrowScopes.removeLast()
    }

    /** Records [symbol] as borrowed for the rest of the current call. */
    fun borrow(symbol: Symbol.DataSymbol) {
        borrowScopes.lastOrNull()?.add(symbol)
    }

    private fun isBorrowed(symbol: Symbol.DataSymbol): Boolean =
        borrowScopes.any { it.contains(symbol) }

    /**
     * Moves [symbol]: it must still be owned on this path and must not be
     * borrowed by the call whose arguments are being checked, then becomes
     * moved.
     */
    fun move(symbol: Symbol.DataSymbol, name: String) {
        use(symbol, name)
        if (isBorrowed(symbol)) {
            throw SemaException("cannot move $name while it is borrowed")
        }
        setState(symbol, OwnState.MOVED)
    }

    /** Marks [symbol] as owning a value again after an initialising assignment. */
    fun reown(symbol: Symbol.DataSymbol) {
        setState(symbol, OwnState.OWNED)
    }

    /** The current frame's states, for checking mutually exclusive branches. */
    fun snapshot(): Map<Symbol.DataSymbol, OwnState> =
        IdentityHashMap(frames.last())

    /** Restores a snapshot into the current frame. */
    fun restore(snapshot: Map<Symbol.DataSymbol, OwnState>) {
        val frame = frames.last()
        frame.clear()
        frame.putAll(snapshot)
    }

    /**
     * The state at a join of paths: a symbol that ends in the same state on
     * every path keeps it; anything else is only possibly moved. [includeBefore]
     * adds the fall-through path of a branch without an `else`.
     */
    fun merge(
        before: Map<Symbol.DataSymbol, OwnState>,
        ends: List<Map<Symbol.DataSymbol, OwnState>>,
        includeBefore: Boolean,
    ): Map<Symbol.DataSymbol, OwnState> {
        val merged = IdentityHashMap<Symbol.DataSymbol, OwnState>()
        for ((symbol, entry) in before) {
            val states = ArrayList<OwnState>(ends.size + 1)
            if (includeBefore) states += entry
            for (end in ends) states += end[symbol] ?: entry
            if (states.isEmpty()) {
                merged[symbol] = entry
                continue
            }
            merged[symbol] = if (states.all { it == states.first() }) states.first() else OwnState.MAYBE_MOVED
        }
        return merged
    }

    /** Saves the state before a loop body is checked. */
    fun enterLoop() {
        loopBases.addLast(snapshot())
    }

    /**
     * Leaves a loop body: the back edge can run with either the entry state or
     * the state the body left, so a move inside the body is only possible
     * after the loop.
     */
    fun leaveLoop() {
        val before = loopBases.removeLast()
        restore(merge(before, listOf(snapshot()), includeBefore = true))
    }

    private fun setState(symbol: Symbol.DataSymbol, state: OwnState) {
        val frame = frames.asReversed().firstOrNull { it.containsKey(symbol) } ?: frames.last()
        frame[symbol] = state
    }
}
