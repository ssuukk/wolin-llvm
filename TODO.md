# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface documented in
`reference/`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.

## Others

- [ ] **Associated types and constants** — `trait S { type Item }` and
  `trait S { const val K: ubyte }`.

## Multitasking OS (`wolin.os` Phase 2 — REU-Swapped Executable Processes)

Phase 1 (`wolin.os` REU-backed threads, O(1) priority scheduler, CIA1 timer
preemption, `Semaphore`/`Mutex`/`EventFlags`/`Mailbox`, `--os`/`--stack-interp`,
Ultimate 64 48 MHz turbo, and `reuReserveBlocks`) is implemented, and the
Phase 1.5 process-window REU bank-swap hook (`osTcbProcBank`/`BaseHi`/`Pages`
+ `osSetTaskProcess` in `kernel.kt` and `OsSwitchRuntime.kt`) is in place.

Remaining Phase 2 items to run independently compiled user `.wproc` binaries
inside a swappable `$3000-$C7FF` (38 KiB) process window backed by 1 REU bank
per process (spec: `docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`,
plan: `docs/superpowers/plans/2026-12-15-reu-process-swapping.md`):

- [x] **Split kernel & process linker scripts and CLI profiles** —
       `c64-os-kernel.ld` (RAM `$0801-$4FFF`, kernel ZP `$0022-$004F`, syscalls
       at `$0900`), `c64-os-proc.ld` / `c64-os-proc-hires.ld` (window
       `$5000-$C7FF`, header `$5000`, code `$5010`, process ZP `$0050-$008F`),
      `-mlto-zp` profile limits in `Linker.kt`, CLI + `wolin-build` profiles.
- [x] **Process-private zero-page swap (`$0050-$008F`)** — `OsSwitchRuntime`
      STASH/FETCHes process ZP on `procBank` change; gated by
      `__os_proc_zp_size` so legacy `--os` keeps its shared ZP.
- [x] **Resident syscall jump table (`$0900`) & user bindings** —
      `OsSyscallRuntime.kt`, `syscall_impl.kt`, `syscalls.kt`; includes
      display ownership and hires syscalls.
- [x] **Process loader, lifecycle, and hires UI** — `loader.kt` validation,
      bank allocator/refcounts, ZP/color/bss seeding, `sysExecReu`, VICE
      process/hires tests.
- [x] **File loader** — `osLoadProcessFromFile` loads PRG `.wproc` images from
      IEC/Meatloaf via KERNAL LOAD, preserves active process windows, and
      rejects truncated images.
- [x] **Multiprocess example** — `examples/multiprocess_os/` (resident kernel plus
      two disk-loaded `.wproc` apps using `sysSend`/`sysRecv`, `build.sh`,
      `README.md`).


## Design-level v2 items (spec §3 and §12)

No plan yet. Each was deferred from v1 for the stated reason.

- [ ] **Exceptions** (`try` / `catch` / `throw`) — LLVM exception handling
      does not exist on the MOS backend (no unwinder); needs a hand-written
      runtime.
- [ ] **Classes and objects** — the packed struct layout, field
      addressing, methods, static trait dispatch, and dynamic trait
      dispatch now exist; the object model and constructors remain.
- [ ] **Array bounds checking** — v1 arrays are fixed-address or global with no
      bounds checks.

## Rejected today — diagnostic catalogue, no date

The grammar is the full Kotlin grammar, so almost everything parses; the
analyser rejects each construct with `Unsupported construct: <name>`. The
catalogue is pinned by `UnsupportedTest` so a silent acceptance fails CI.
Nothing below has a plan; several are unlikely to ever be implemented.

- **Types and declarations:** generics, inheritance, constructors, `vararg`,
      annotations, type aliases, nullable types (`T?`), `dynamic`, multiple
      variable declarations (`var x, y`), nested functions, anonymous
      functions, property accessors (`get` / `set`), delegated properties
      (`by`).
- **Expressions and operators:** `as` / `as?`, `is` / type tests, safe calls
      (`?`), elvis (`?:`), ranges and `in`, `!!`, callable references (`::`),
      collection literals, object literals, `this` / `super`, infix calls
      other than `xor`, `shl`, `shr`, `ushr` (`a and b`, `a gcd b`, …).
- **Imports:** `import … as <alias>`.
- **Coroutines:** suspend.
- **Double:** double precision types
