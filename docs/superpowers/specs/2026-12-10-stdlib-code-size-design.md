# Stdlib code-size work — design

**Status:** approved by the requesting user ("yes, please" to applying ranks 2–5).

## Intent

Reduce C64 code memory in the stdlib. IEC I/O speed is irrelevant; only
bytes in the image matter. Scope is the stdlib and the examples that link it.

## Measured baseline

`.text` from `readelf -SW`:

| Program | Baseline |
|---|---|
| `examples/io_streams.prg` | 15,326 B |
| `examples/openai_client.prg` | 20,186 B |

Audit findings this design implements (read-only reviewer audit, plus own
builds): trait defaults are copied per implementor and LTO inlines each copy;
`noinline` on the heavy copies recovers 14–18% on io programs and 7.8% on
`openai_client`; a shared trait-cell helper is worse (+84% on concrete
builds); File's override removal (−21.8%) changes channel behaviour and is
deferred.

## Goals

- `noinline` the six heavy `Reader`/`Writer` defaults.
- `noinline` the heavy `meatloaf` methods that are currently inlined and
  duplicated across call sites.
- Keep behaviour identical: modifiers only, no logic changes.
- Record a measured before/after for both examples.

## Non-goals

- Rank 1: deleting `File`'s overrides and inheriting defaults. It changes
  per-byte `CHKIN`/`CHKOUT` behaviour, SA=2 framing, and `emptyWriteResult`
  semantics; needs VICE/hardware validation the user excluded.
- Shared `noinline` free functions over trait cells: measured to grow
  concrete builds by 84%.
- Merging the two `jsonWriteEscaped` loops: there is no `string`→`ubyte[]`
  view or cast in the language, so a shared loop is not expressible without
  a callback (which costs code).
- Deduplicating `HttpClient`/`DosChannel` plumbing: no linked example uses
  `DosChannel`, so the measured saving on real programs is zero.
- Speed work of any kind.

## Approaches considered

1. **`noinline` the duplicated bodies (chosen).** One modifier per function;
   LTO stops cloning them into every caller and into each implementor chain.
   Risk is confined to builds where devirtualised inlining was helping; the
   two real examples are measured before and after.
2. Shared free functions taking trait cells (rejected by measurement).
3. Deleting implementor overrides (deferred, behaviour risk).

## Decisions

- Apply `noinline` only where the audit measured a reduction on a real
  example; revert any single modifier that grows a real example.
- Do not touch `examples/*.wtk` sources; only their rebuilt `.prg` outputs
  (git-ignored) are used for measurement.
- No behaviour assertions are added: the change cannot alter semantics, and
  the only runtime harness for `meatloaf` requires VICE, which the user
  excluded. Verification is compile + measured `.text` + the existing
  non-IT test suite.
