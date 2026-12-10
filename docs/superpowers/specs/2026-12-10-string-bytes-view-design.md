# `strBytes` view — design

**Status:** approved by the requesting user ("yes").

## Intent

A `string` is a 2-byte `ptr i8` to NUL-terminated PETSCII bytes; an
`ubyte[]` is a 2-byte pointer to an unsized byte view. Give the language an
explicit, zero-cost `string → ubyte[]` view so duplicate string/buffer
overloads in the stdlib can forward to one body. The previous audit measured
that duplicate bodies now cost ~0.5–1 KB because `noinline` prevents LTO from
merging them.

## Goals

- Builtin `strBytes(s: string): ubyte[]`, a bitcast with no runtime code.
- Reject a non-string operand and wrong arity with a clear message.
- Collapse measured duplicate overloads in `io.wtk`, `meatloaf.wtk`, and
  `string.wtk` where semantics are exactly equivalent.

## Non-goals

- `ubyte[] → string`. Unsafe (no length, no NUL obligation); would let string
  operations read past a buffer. Not needed for the overload merges.
- Implicit assignability. It would change overload resolution and the
  explicitness model; `strBytes` stays an explicit builtin like `slice`.
- An owning copy; this is a non-owning view.

## Constraints

- Both types map to `IrType.Ptr` (`TypeMapper.kt:20-21`), so the conversion
  emits no instruction.
- Slice element access is `volatile`; speed is irrelevant.
- Source strings are PETSCII-converted at compile time; the view exposes those
  bytes unchanged.
- Builtins are AST nodes built in `AstBuilder`, typed in `TypeChecker`, emitted
  in `ExprEmitter` (`addrOf`, `slice`, `sizeOf` are the precedent).

## Approach

One new expression node `StrBytesExpr(value, type)`. `AstBuilder` recognizes
the call and checks arity/type-argument form. `TypeChecker` requires the
operand to be `string` and types the node `ubyte[]`. `ExprEmitter` emits the
operand pointer unchanged. `AstCopy` copies the node for generic
monomorphisation. Docs: add to the builtins section in `reference/Functions.md`.

## Decisions

- Name `strBytes`, not `strToBytes`: `to*` in this language changes a value's
  representation; this is a reinterpretation.
- One direction only; the reverse is left out until a NUL-checked form is
  designed.

## Measured outcome (applied, then reverted)

Forwarding the string overloads to the buffer overloads with `maxLen = 0xffff`
grew both real examples: `io_streams` 0x336c → 0x3387 (+27 B), `openai_client`
0x4694 → 0x46b1 (+29 B). The forwarder forces the buffer body to be linked in
programs that previously linked only the string variant. Reverted.

The builtin ships as a zero-cost view; overload merging is a per-program
tradeoff, not a library-wide win: it pays only when both variants are already
reachable.

## Review fix

`StrBytesExpr` is composite: every IR walk that recurses into `slice` must
also recurse into its operand, or expressions needing a frame slot (trait-arg
cells, closures, inlined-call result slots) crash during emission. Added to
`StmtEmitter` (slot allocation, label names, defer scopes), `ModuleEmitter`
(var refs, stack use, returns), and `GlobalInitEmitter`. Regression test:
`strBytes operand needing a trait cell still emits`.
