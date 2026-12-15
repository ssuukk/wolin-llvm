package pl.qus.wolin.sema

import java.util.IdentityHashMap

/** The best-effort compile-time state of one `own T` handle. */
enum class OwnState { OWNED, MOVED, MAYBE_MOVED }

/**
 * Tracks the ownership state of `own T` locals and parameters while a
 * function body is checked, plus the flow facts proving a nullable `own T?`
 * is non-null.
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
    private val nonNullFrames = ArrayDeque<MutableSet<Symbol.DataSymbol>>()
    private val mutationScopes = ArrayDeque<MutableSet<Symbol.DataSymbol>>()
    private var touchSuppressed = 0
    private val loopBases = ArrayDeque<Map<Symbol.DataSymbol, OwnState>>()
    private val borrowScopes = ArrayDeque<MutableSet<Symbol.DataSymbol>>()

    init {
        frames.addLast(IdentityHashMap())
        nonNullFrames.addLast(identitySet())
    }

    private fun identitySet(): MutableSet<Symbol.DataSymbol> =
        java.util.Collections.newSetFromMap(IdentityHashMap())

    /** Drops every tracked state; called when a whole program is re-checked. */
    fun reset() {
        frames.clear()
        frames.addLast(IdentityHashMap())
        nonNullFrames.clear()
        nonNullFrames.addLast(identitySet())
        mutationScopes.clear()
        touchSuppressed = 0
        loopBases.clear()
        borrowScopes.clear()
    }

    /** Enters a function or non-inlined lambda body: a fresh ownership frame. */
    fun enterFunction() {
        frames.addLast(IdentityHashMap())
        nonNullFrames.addLast(identitySet())
    }

    /** Leaves the innermost function/lambda frame. */
    fun leaveFunction() {
        if (frames.size > 1) {
            frames.removeLast()
            nonNullFrames.removeLast()
        }
    }

    /** Marks a freshly declared `own T` local or parameter as owning its value. */
    fun declare(symbol: Symbol.DataSymbol) {
        frames.last()[symbol] = OwnState.OWNED
        nonNullFrames.last().remove(symbol)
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

    private fun isNullableOwner(symbol: Symbol.DataSymbol): Boolean =
        symbol.type.kind == TypeKind.OWN && symbol.type.nullable

    private fun recordTouch(symbol: Symbol.DataSymbol) {
        if (touchSuppressed > 0 || !isNullableOwner(symbol)) return
        mutationScopes.forEach { it.add(symbol) }
    }

    /** Records a real assignment/initialisation making [symbol] known non-null. */
    fun markNonNull(symbol: Symbol.DataSymbol) {
        if (!isNullableOwner(symbol)) return
        nonNullFrames.last().add(symbol)
        recordTouch(symbol)
    }

    /** Records a real assignment/move that clears [symbol]'s non-null fact. */
    fun clearNonNull(symbol: Symbol.DataSymbol) {
        if (!isNullableOwner(symbol)) return
        nonNullFrames.last().remove(symbol)
        recordTouch(symbol)
    }

    /** Applies flow facts for a branch without recording a mutation. */
    fun applyNonNull(symbols: Collection<Symbol.DataSymbol>) {
        for (symbol in symbols) {
            if (isNullableOwner(symbol)) nonNullFrames.last().add(symbol)
        }
    }

    fun isNonNull(symbol: Symbol.DataSymbol): Boolean =
        nonNullFrames.asReversed().any { it.contains(symbol) }

    /** The current frame's non-null facts, for branch/loop flow. */
    fun snapshotNull(): Set<Symbol.DataSymbol> {
        val copy = identitySet()
        copy.addAll(nonNullFrames.last())
        return copy
    }

    /** Restores non-null facts into the current frame without touching scopes. */
    fun restoreNull(snapshot: Set<Symbol.DataSymbol>) {
        val frame = nonNullFrames.last()
        frame.clear()
        frame.addAll(snapshot)
    }

    /** Clears non-null facts for [symbols] in the current frame without recording touches. */
    fun removeNullFacts(symbols: Collection<Symbol.DataSymbol>) {
        val frame = nonNullFrames.last()
        for (symbol in symbols) frame.remove(symbol)
    }

    /** Clears all non-null facts in the current frame without recording touches. */
    fun clearNullFacts() {
        nonNullFrames.last().clear()
    }

    fun enterMutationScope() {
        mutationScopes.addLast(identitySet())
    }

    fun leaveMutationScope(): Set<Symbol.DataSymbol> {
        val scope = if (mutationScopes.isNotEmpty()) mutationScopes.removeLast() else identitySet()
        val copy = identitySet()
        copy.addAll(scope)
        return copy
    }

    fun suppressTouches() {
        touchSuppressed++
    }

    fun resumeTouches() {
        if (touchSuppressed > 0) touchSuppressed--
    }

    /**
     * Starts tracking the owners borrowed by the arguments of one call. The
     * set is live from the borrow argument's position to the end of the call.
     */
    fun beginBorrowScope() {
        borrowScopes.addLast(identitySet())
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
     * moved. A nullable owner's non-null fact is cleared.
     */
    fun move(symbol: Symbol.DataSymbol, name: String) {
        use(symbol, name)
        if (isBorrowed(symbol)) {
            throw SemaException("cannot move $name while it is borrowed")
        }
        setState(symbol, OwnState.MOVED)
        if (isNullableOwner(symbol)) {
            nonNullFrames.last().remove(symbol)
            recordTouch(symbol)
        }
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
