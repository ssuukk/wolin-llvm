# Tuple Returns and Destructuring Design (GUI-L05)

## Decision

Go. Implement the restricted tuple-return sugar described below. The measured
code-size delta against packed `uword` return packing is 0 bytes for the
2×ubyte `read2()` + destructuring case (65-byte PRG for both forms), within
the +64-byte gate.

## Alternatives

1. **Packed `uword` returns** — current style: pack 2×`ubyte` or a byte plus
   status bits into one `uword`; callers unpack with `.lo`/`.hi`, shifts, and
   masks. Smallest calls, but error-prone at every call site and does not
   generalize to more than two values.
2. **`out` parameters** — pass pointers to caller locals. No register-pair
   pressure, but call-site locals must be declared and initialized first, and
   the function cannot return immediately from an expression.
3. **Restricted sret tuple** — hidden trailing `ptr` out parameter, `void`
   LLVM return, packed component stores. Caller allocates one packed stack
   temporary per call and destructuring loads components into named locals.
   This is the chosen ABI.

## ABI and restrictions

- Tuple return type: 2–4 scalar elements (`byte`, `ubyte`, `word`, `uword`,
  `udword`, `dword`, `bool`, `float`, `string`).
- Only free, non-inline functions. No methods, trait methods, lambdas,
  closures, function types, fixed-address or external functions, or `out`
  interaction.
- Tuple literals only as the immediate value of `return` in a tuple-returning
  function. No tuple variables, parameters, fields, arrays, assignments, or
  first-class values.
- Destructuring declarations only as `val`/`var (name, ...) = <call>` at local
  scope. Components are ordinary locals with normal mutability.
- LLVM signature: `define void @"..."(params..., ptr %__tuple_out)`; each
  component is stored at the packed offset (`sizeOf` sums, no padding) and the
  function ends with `ret void` at every return site.
- Caller allocates `alloca [N x i8]` in the entry block, passes it as the
  trailing argument, and loads each component as its destination local.

## Size measurement

`TupleReturnRunTest` compiles and runs both:

- `fun read2(a: ubyte): (ubyte, ubyte)` with `val (n, f) = read2(4)`;
- `fun read2(a: ubyte): uword` with packed `n.toUword() + flags.toUword() * 256`
  and `.lo`/`.hi` unpacking.

Both PRG outputs are 65 bytes; delta = 0 bytes (budget: ≤ +64 bytes).
VICE also verifies `(ubyte, ubyte)`, `(uword, ubyte)`, and branch-return
paths in `TupleReturnRunTest`.

## Risks

- Function pointer/closure calls cannot carry tuple types (rejected).
- Tuple-returning functions are not inlined; call overhead matches an ordinary
  free function and pointer argument.
- The hidden pointer argument may cost more when the tuple has many components
  or call sites allocate multiple temporaries; the 2–4 scalar ceiling and
  entry-block temp allocation bound this.
